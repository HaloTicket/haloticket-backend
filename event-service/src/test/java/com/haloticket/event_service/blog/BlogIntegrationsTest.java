package com.haloticket.event_service.blog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.event_service.shared.authz.CallerIds;
import com.haloticket.event_service.blog.entity.BlogAuxiliary.Media;
import com.haloticket.event_service.blog.entity.BlogNotificationOutbox;
import com.haloticket.event_service.blog.entity.BlogTaxonomy.Category;
import com.haloticket.event_service.blog.model.BlogModel.MediaStatus;
import com.haloticket.event_service.blog.repository.*;
import com.haloticket.event_service.blog.service.BlogMediaService;
import com.haloticket.event_service.blog.service.BlogMediaStorageClient;
import com.haloticket.event_service.blog.service.BlogNotificationOutboxPublisher;
import com.haloticket.event_service.blog.service.BlogViewService;
import com.haloticket.event_service.shared.client.UserServiceClient;
import com.haloticket.event_service.bootstrap.DataInitializer;
import com.haloticket.event_service.shared.config.DatabaseSchemaInitializer;
import com.haloticket.event_service.shared.config.JwtRoleConverter;
import com.haloticket.event_service.shared.client.OrganizerEligibilityResponse;
import jakarta.servlet.http.Cookie;
import com.haloticket.event_service.organizer.entity.OrganizerMember;
import com.haloticket.event_service.organizer.model.OrganizerMemberRole;
import com.haloticket.event_service.organizer.repository.OrganizerMemberRepository;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Kiểm thử tích hợp cho các thành phần tích hợp Blog:
 * (1) S3 riêng tư qua media-service (kiểm tra magic bytes/size, draft riêng tư, công khai chỉ ảnh phiên bản đang xuất bản, không xóa ảnh phiên bản lịch sử),
 * (2) Redis cache-aside (visibility gate, hủy cache sau commit, fallback an toàn khi Redis lỗi) và chống trùng lặp lượt xem,
 * (3) Transactional outbox phát sự kiện thông báo kiểm duyệt sang Kafka với eventId ổn định và deep link.
 */
@org.springframework.test.context.ActiveProfiles("h2test")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:blogintegrations;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "spring.sql.init.mode=never",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "blog.seed-default-categories=false",
        "blog.cache.enabled=true",
        "interaction.mongo.initialize=false",
        "blog.notification.outbox-poll-ms=600000",
        "spring.kafka.bootstrap-servers=127.0.0.1:1",
        "spring.kafka.listener.auto-startup=false",
        "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://issuer.example",
        "spring.security.oauth2.resourceserver.jwt.jwk-set-uri=https://issuer.example/jwks"
})
@AutoConfigureMockMvc
class BlogIntegrationsTest {

    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, String> redisStore = new ConcurrentHashMap<>();
    private final AtomicBoolean redisDown = new AtomicBoolean(false);
    private final Map<String, byte[]> fakeS3 = new ConcurrentHashMap<>();

    @Autowired MockMvc mvc;
    @Autowired JwtRoleConverter converter;
    @Autowired CallerIds callerIds;
    @Autowired BlogPostRepository posts;
    @Autowired BlogRevisionRepository revisions;
    @Autowired BlogRevisionTagRepository revisionTags;
    @Autowired BlogRevisionEventRepository revisionEvents;
    @Autowired BlogModerationLogRepository logs;
    @Autowired BlogCategoryRepository categories;
    @Autowired BlogTagRepository tags;
    @Autowired BlogMediaRepository media;
    @Autowired BlogNotificationOutboxRepository outbox;
    @Autowired BlogMediaService mediaService;
    @Autowired BlogNotificationOutboxPublisher outboxPublisher;

    @MockitoBean DataInitializer dataInitializer;
    @MockitoBean DatabaseSchemaInitializer schemaInitializer;
    @MockitoBean UserServiceClient users;
    @MockitoBean BlogMediaStorageClient storageClient;
    @MockitoBean StringRedisTemplate redisTemplate;
    @MockitoBean KafkaTemplate<String, Object> kafkaTemplate;

    String catId;
    byte[] validPng;

    @SuppressWarnings("unchecked")
    @Autowired EventOrganizerRepository organizers;

    @Autowired OrganizerMemberRepository organizationMembers;

    @BeforeEach
    void setUp() throws Exception {
        outbox.deleteAll();
        logs.deleteAll();
        revisionTags.deleteAll();
        revisionEvents.deleteAll();
        posts.deleteAll();
        revisions.deleteAll();
        media.deleteAll();
        tags.deleteAll();
        categories.deleteAll();
        organizationMembers.deleteAll();
        organizers.deleteAll();
        EventOrganizer organizer = organizers.save(EventOrganizer.builder().name("Approved organizer")
                .userId("u-org-a").build());
        organizationMembers.save(OrganizerMember.builder().organizerId(organizer.getId())
                .userId("u-org-a").role(OrganizerMemberRole.OWNER).build());
        callerIds.clear();
        redisStore.clear();
        redisDown.set(false);
        fakeS3.clear();

        validPng = createPngBytes();

        when(users.getOrganizerEligibility(anyString())).thenAnswer(call -> {
            String subject = call.getArgument(0, String.class);
            String userId = "u-" + subject.replaceFirst("^kc-", "");
            return new OrganizerEligibilityResponse(subject.contains("org"), userId, null, null);
        });

        Category cat = new Category();
        cat.setName("Tin tức");
        cat.setSlug("tin-tuc");
        cat.setDisplayOrder(1);
        catId = categories.save(cat).getId();

        // Giả lập media-service S3 công khai dùng chung
        when(storageClient.uploadPublic(any(), anyString(), anyString(), anyString())).thenAnswer(inv -> {
            byte[] bytes = inv.getArgument(0);
            String folder = inv.getArgument(3);
            String key = folder + "/" + UUID.randomUUID() + ".png";
            fakeS3.put(key, bytes);
            return new BlogMediaStorageClient.UploadResult(
                    key, "https://haloticket-media-bucket.s3.ap-southeast-1.amazonaws.com/" + key);
        });
        doAnswer(inv -> {
            fakeS3.remove(inv.getArgument(0, String.class));
            return null;
        }).when(storageClient).delete(anyString());

        // Giả lập StringRedisTemplate với công tắc mô phỏng mất kết nối Redis
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenAnswer(inv -> {
            if (redisDown.get()) throw new RedisConnectionFailureException("Redis down");
            return ops;
        });
        when(ops.get(anyString())).thenAnswer(inv -> {
            if (redisDown.get()) throw new RedisConnectionFailureException("Redis down");
            return redisStore.get(inv.getArgument(0, String.class));
        });
        doAnswer(inv -> {
            if (redisDown.get()) throw new RedisConnectionFailureException("Redis down");
            redisStore.put(inv.getArgument(0, String.class), inv.getArgument(1, String.class));
            return null;
        }).when(ops).set(anyString(), anyString(), any(Duration.class));
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenAnswer(inv -> {
            if (redisDown.get()) throw new RedisConnectionFailureException("Redis down");
            return redisStore.putIfAbsent(inv.getArgument(0, String.class), inv.getArgument(1, String.class)) == null;
        });
        when(ops.increment(anyString())).thenAnswer(inv -> {
            if (redisDown.get()) throw new RedisConnectionFailureException("Redis down");
            String key = inv.getArgument(0, String.class);
            long next = Long.parseLong(redisStore.getOrDefault(key, "0")) + 1L;
            redisStore.put(key, String.valueOf(next));
            return next;
        });
        when(redisTemplate.delete(anyString())).thenAnswer(inv -> {
            if (redisDown.get()) throw new RedisConnectionFailureException("Redis down");
            return redisStore.remove(inv.getArgument(0, String.class)) != null;
        });
        when(redisTemplate.delete(anyCollection())).thenAnswer(inv -> {
            if (redisDown.get()) throw new RedisConnectionFailureException("Redis down");
            Collection<String> keys = inv.getArgument(0);
            long removed = 0;
            for (String k : keys) if (redisStore.remove(k) != null) removed++;
            return removed;
        });

        when(kafkaTemplate.send(anyString(), anyString(), any())).thenReturn(CompletableFuture.completedFuture(null));
    }

    @Test
    void publicS3MediaValidationDeliveryAndHistoricProtection() throws Exception {
        // 1. Từ chối SVG và HTML giả danh PNG
        MockMultipartFile svg = new MockMultipartFile("file", "x.svg", "image/svg+xml", "<svg><script/></svg>".getBytes());
        mvc.perform(as(multipart("/api/organizer/blog/media").file(svg), "org-a"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.data.code").value("BLOG_MEDIA_UNSUPPORTED_TYPE"));

        MockMultipartFile fakePng = new MockMultipartFile("file", "evil.png", "image/png", "<html>not png</html>".getBytes());
        mvc.perform(as(multipart("/api/organizer/blog/media").file(fakePng), "org-a"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.data.code").value("BLOG_MEDIA_UNSUPPORTED_TYPE"));

        // 2. Upload ảnh PNG hợp lệ -> lưu objectKey vào blog_media và trả URL công khai S3
        MockMultipartFile coverFile = new MockMultipartFile("file", "cover.png", "image/png", validPng);
        JsonNode uploaded1 = performJson(as(multipart("/api/organizer/blog/media").file(coverFile).param("kind", "cover"), "org-a"), 201);
        String media1Id = uploaded1.at("/data/id").asText();
        String expectedPublicPrefix = "https://haloticket-media-bucket.s3.ap-southeast-1.amazonaws.com/blog/covers/";
        assertThat(uploaded1.at("/data/url").asText()).startsWith(expectedPublicPrefix);

        Media persisted = media.findById(media1Id).orElseThrow();
        assertThat(persisted.getObjectKey()).startsWith("blog/covers/");
        assertThat(persisted.getObjectKey()).doesNotContain("https://");
        String expectedPublicUrl = "https://haloticket-media-bucket.s3.ap-southeast-1.amazonaws.com/" + persisted.getObjectKey();

        // Upload thêm 1 ảnh mồ côi không gắn vào bài nào
        JsonNode orphan = performJson(as(multipart("/api/organizer/blog/media")
                .file(new MockMultipartFile("file", "orphan.png", "image/png", validPng)), "org-a"), 201);
        String orphanId = orphan.at("/data/id").asText();

        // 3. Tạo bài nháp gắn ảnh media1 -> response quản trị trả URL S3 công khai
        JsonNode created = performJson(as(post("/api/organizer/blog/posts")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "title", "Bài có ảnh bìa dùng chung S3",
                        "excerpt", "Mô tả bài viết",
                        "content", Map.of("type", "doc", "content", List.of(
                                Map.of("type", "paragraph", "content", List.of(Map.of("type", "text", "text", "Nội dung bài viết"))),
                                Map.of("type", "image", "attrs", Map.of("mediaId", media1Id, "alt", "Ảnh minh họa"))
                        )),
                        "categoryId", catId,
                        "coverMediaId", media1Id
                ))), "org-a"), 201);
        String postId = created.at("/data/id").asText();
        String slug = created.at("/data/slug").asText();
        String rev1Id = created.at("/data/latestRevision/id").asText();
        long rev1Version = created.at("/data/latestRevision/version").asLong();

        assertThat(created.at("/data/media/" + media1Id).asText()).isEqualTo(expectedPublicUrl);

        // 4. Gửi duyệt & Admin phê duyệt -> public API trả trực tiếp URL S3 công khai
        JsonNode submitted = performJson(as(post("/api/organizer/blog/posts/" + postId + "/submit")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("expectedRevisionId", rev1Id, "expectedVersion", rev1Version))), "org-a"), 200);
        long rev1PendingVer = submitted.at("/data/latestRevision/version").asLong();

        JsonNode approved1 = performJson(as(post("/api/admin/blog/moderation/" + rev1Id + "/approve")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("expectedVersion", rev1PendingVer, "reason", "Nội dung đạt chuẩn"))), "admin-1"), 200);
        long rev1ApprovedVer = approved1.at("/data/latestRevision/version").asLong();

        mvc.perform(get("/api/blog/posts/" + slug))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.coverImage").value(expectedPublicUrl))
                .andExpect(jsonPath("$.data.media." + media1Id).value(expectedPublicUrl));

        // 5. BTC tạo v2 bỏ media1 và được duyệt -> v1 lịch sử vẫn tham chiếu nên media1 không bị xóa
        JsonNode draft2 = performJson(as(patch("/api/organizer/blog/posts/" + postId + "/draft")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "expectedRevisionId", rev1Id,
                        "expectedVersion", rev1ApprovedVer,
                        "coverMediaId", "",
                        "content", Map.of("type", "doc", "content", List.of(
                                Map.of("type", "paragraph", "content", List.of(Map.of("type", "text", "text", "Phiên bản 2 không còn ảnh cũ")))
                        ))
                ))), "org-a"), 200);
        String rev2Id = draft2.at("/data/latestRevision/id").asText();
        long rev2Ver = draft2.at("/data/latestRevision/version").asLong();
        JsonNode sub2 = performJson(as(post("/api/organizer/blog/posts/" + postId + "/submit")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("expectedRevisionId", rev2Id, "expectedVersion", rev2Ver))), "org-a"), 200);
        performJson(as(post("/api/admin/blog/moderation/" + rev2Id + "/approve")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("expectedVersion", sub2.at("/data/latestRevision/version").asLong()))), "admin-1"), 200);

        // Dọn dẹp media mồ côi: orphanId bị xóa qua storageClient.delete, còn media1Id (được v1 lịch sử tham chiếu) PHẢI được giữ nguyên!
        int deleted = mediaService.cleanupUnreferencedMedia(Duration.ZERO);
        assertThat(deleted).isEqualTo(1);
        assertThat(media.findById(orphanId).orElseThrow().getStatus()).isEqualTo(MediaStatus.DELETED);
        assertThat(media.findById(media1Id).orElseThrow().getStatus()).isEqualTo(MediaStatus.READY);
        verify(storageClient).delete(media.findById(orphanId).orElseThrow().getObjectKey());
        verify(storageClient, never()).delete(persisted.getObjectKey());
    }

    @Test
    void redisCacheAsideVisibilityGateFallbackViewsDedupAndIsoUtcTimestamps() throws Exception {
        // Admin tạo và xuất bản bài chính thức
        JsonNode created = performJson(as(post("/api/admin/blog/posts")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "title", "Bài kiểm thử Redis và lượt xem",
                        "excerpt", "Mô tả ngắn",
                        "content", Map.of("type", "doc", "content", List.of(
                                Map.of("type", "paragraph", "content", List.of(Map.of("type", "text", "text", "Nội dung công khai")))
                        )),
                        "categoryId", catId
                ))), "admin-1"), 201);
        String postId = created.at("/data/id").asText();
        String slug = created.at("/data/slug").asText();
        String revId = created.at("/data/latestRevision/id").asText();
        long revVer = created.at("/data/latestRevision/version").asLong();

        performJson(as(post("/api/admin/blog/posts/" + postId + "/publish")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("expectedRevisionId", revId, "expectedVersion", revVer))), "admin-1"), 200);

        // Đọc công khai lần 1 -> nạp cache Redis và kiểm tra timestamp chuẩn ISO UTC kết thúc bằng 'Z'
        JsonNode detail1 = performJson(get("/api/blog/posts/" + slug), 200);
        String publishedAt = detail1.at("/data/publishedAt").asText();
        assertThat(publishedAt).endsWith("Z");
        assertThat(Instant.parse(publishedAt)).isNotNull();
        assertThat(redisStore.keySet().stream().anyMatch(k -> k.startsWith("blog:post:"))).isTrue();

        // Đọc danh sách và danh mục -> nạp cache Redis
        performJson(get("/api/blog/posts"), 200);
        performJson(get("/api/blog/categories"), 200);
        assertThat(redisStore).containsKey("blog:categories");
        assertThat(redisStore.keySet().stream().anyMatch(k -> k.startsWith("blog:list:"))).isTrue();

        // Ghi nhận lượt xem ẩn danh: lần 1 tăng viewCount và cấp cookie ht_blog_vid; lần 2 cùng cookie bị dedup
        MvcResult view1 = mvc.perform(post("/api/blog/posts/" + slug + "/views"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.counted").value(true))
                .andExpect(jsonPath("$.data.viewCount").value(1))
                .andReturn();
        String setCookie = view1.getResponse().getHeader("Set-Cookie");
        assertThat(setCookie).contains(BlogViewService.ANONYMOUS_COOKIE_NAME + "=").contains("HttpOnly");
        String cookieVal = setCookie.split(";")[0].split("=")[1];

        mvc.perform(post("/api/blog/posts/" + slug + "/views").cookie(new Cookie(BlogViewService.ANONYMOUS_COOKIE_NAME, cookieVal)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.counted").value(false))
                .andExpect(jsonPath("$.data.viewCount").value(1));

        // Preview luôn bị loại trừ khỏi thống kê lượt xem
        mvc.perform(post("/api/blog/posts/" + slug + "/views").param("preview", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.counted").value(false))
                .andExpect(jsonPath("$.data.viewCount").value(1));

        // Người dùng đăng nhập dedup theo canonical userId
        mvc.perform(as(post("/api/blog/posts/" + slug + "/views"), "org-reader"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.counted").value(true))
                .andExpect(jsonPath("$.data.viewCount").value(2));
        mvc.perform(as(post("/api/blog/posts/" + slug + "/views"), "org-reader"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.counted").value(false))
                .andExpect(jsonPath("$.data.viewCount").value(2));

        // Safe fallback khi Redis mất kết nối: API đọc công khai vẫn hoạt động từ PostgreSQL
        redisDown.set(true);
        mvc.perform(get("/api/blog/posts/" + slug))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.viewCount").value(2));
        redisDown.set(false);

        // Ngừng công khai -> after-commit hủy cache và DB visibility gate bảo đảm trả 404 ngay lập tức
        String listGenBefore = redisStore.getOrDefault("blog:gen:list", "0");
        performJson(as(post("/api/admin/blog/posts/" + postId + "/unpublish")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("reason", "Gỡ kiểm thử cache"))), "admin-1"), 200);
        assertThat(redisStore.get("blog:gen:list")).isNotEqualTo(listGenBefore);
        mvc.perform(get("/api/blog/posts/" + slug)).andExpect(status().isNotFound());
        mvc.perform(post("/api/blog/posts/" + slug + "/views")).andExpect(status().isNotFound());
    }

    @Test
    void transactionalOutboxCapturesSubmitRejectApproveAndUnpublishAndPublishesToKafka() throws Exception {
        // BTC tạo bài và gửi duyệt -> sinh outbox BLOG_SUBMITTED cho ADMIN
        JsonNode created = performJson(as(post("/api/organizer/blog/posts")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "title", "Bài kiểm thử thông báo",
                        "excerpt", "Mô tả",
                        "content", Map.of("type", "doc", "content", List.of(
                                Map.of("type", "paragraph", "content", List.of(Map.of("type", "text", "text", "Nội dung bài viết")))
                        )),
                        "categoryId", catId
                ))), "org-a"), 201);
        String postId = created.at("/data/id").asText();
        String rev1Id = created.at("/data/latestRevision/id").asText();
        long rev1Ver = created.at("/data/latestRevision/version").asLong();

        JsonNode sub1 = performJson(as(post("/api/organizer/blog/posts/" + postId + "/submit")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("expectedRevisionId", rev1Id, "expectedVersion", rev1Ver))), "org-a"), 200);
        long rev1PendingVer = sub1.at("/data/latestRevision/version").asLong();

        // Admin từ chối kèm lý do -> sinh outbox BLOG_REJECTED cho BTC
        JsonNode rej1 = performJson(as(post("/api/admin/blog/moderation/" + rev1Id + "/reject")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("expectedVersion", rev1PendingVer, "reason", "Cần bổ sung nguồn ảnh"))), "admin-1"), 200);

        // BTC tạo v2 -> gửi duyệt -> Admin duyệt kèm ghi chú -> Admin ngừng công khai kèm lý do
        JsonNode draft2 = performJson(as(patch("/api/organizer/blog/posts/" + postId + "/draft")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "expectedRevisionId", rev1Id,
                        "expectedVersion", rej1.at("/data/latestRevision/version").asLong(),
                        "title", "Bài kiểm thử thông báo v2"
                ))), "org-a"), 200);
        String rev2Id = draft2.at("/data/latestRevision/id").asText();
        JsonNode sub2 = performJson(as(post("/api/organizer/blog/posts/" + postId + "/submit")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "expectedRevisionId", rev2Id,
                        "expectedVersion", draft2.at("/data/latestRevision/version").asLong()
                ))), "org-a"), 200);
        performJson(as(post("/api/admin/blog/moderation/" + rev2Id + "/approve")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "expectedVersion", sub2.at("/data/latestRevision/version").asLong(),
                        "reason", "Đã kiểm duyệt"
                ))), "admin-1"), 200);
        performJson(as(post("/api/admin/blog/posts/" + postId + "/unpublish")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("reason", "Vi phạm bản quyền"))), "admin-1"), 200);

        List<BlogNotificationOutbox> rows = outbox.findAll();
        assertThat(rows).extracting(BlogNotificationOutbox::getEventType)
                .containsExactlyInAnyOrder("BLOG_SUBMITTED", "BLOG_REJECTED", "BLOG_SUBMITTED", "BLOG_APPROVED", "BLOG_UNPUBLISHED");
        assertThat(rows).allSatisfy(r -> assertThat(r.getStatus()).isEqualTo(BlogNotificationOutbox.STATUS_PENDING));

        // Phát toàn bộ outbox sang Kafka
        int sent = outboxPublisher.publishDue();
        assertThat(sent).isEqualTo(5);
        assertThat(outbox.findAll()).allSatisfy(r -> {
            assertThat(r.getStatus()).isEqualTo(BlogNotificationOutbox.STATUS_PUBLISHED);
            assertThat(r.getPublishedAt()).isNotNull();
        });

        ArgumentCaptor<JsonNode> payloadCaptor = ArgumentCaptor.forClass(JsonNode.class);
        verify(kafkaTemplate, times(5)).send(eq("haloticket.blog.notification.v1"), eq(postId), payloadCaptor.capture());
        List<JsonNode> payloads = payloadCaptor.getAllValues();

        JsonNode submittedPayload = payloads.stream().filter(p -> "BLOG_SUBMITTED".equals(p.path("eventType").asText())).findFirst().orElseThrow();
        assertThat(submittedPayload.path("recipientUserId").asText()).isEqualTo("ADMIN");
        assertThat(submittedPayload.path("deepLink").asText()).startsWith("/admin/blog/moderation/");
        assertThat(submittedPayload.path("eventId").asText()).startsWith("blog:SUBMITTED:");

        JsonNode rejectedPayload = payloads.stream().filter(p -> "BLOG_REJECTED".equals(p.path("eventType").asText())).findFirst().orElseThrow();
        assertThat(rejectedPayload.path("recipientUserId").asText()).isEqualTo("u-org-a");
        assertThat(rejectedPayload.path("reason").asText()).isEqualTo("Cần bổ sung nguồn ảnh");
        assertThat(rejectedPayload.path("deepLink").asText()).isEqualTo("/organizer/my-posts");

        JsonNode unpubPayload = payloads.stream().filter(p -> "BLOG_UNPUBLISHED".equals(p.path("eventType").asText())).findFirst().orElseThrow();
        assertThat(unpubPayload.path("recipientUserId").asText()).isEqualTo("u-org-a");
        assertThat(unpubPayload.path("reason").asText()).isEqualTo("Vi phạm bản quyền");
    }

    private <T extends AbstractMockHttpServletRequestBuilder<T>> T as(T request, String who) {
        List<String> roles = who.startsWith("admin") ? List.of("ROLE_USER", "ROLE_ADMIN") : List.of("ROLE_USER");
        Jwt jwt = Jwt.withTokenValue("kc-" + who).header("alg", "none").subject("kc-" + who).claim("roles", roles).build();
        return request.with(authentication(converter.convert(jwt))).header("Authorization", "kc-" + who);
    }

    private JsonNode performJson(RequestBuilder request, int expectedStatus) throws Exception {
        MvcResult result = mvc.perform(request).andExpect(status().is(expectedStatus)).andReturn();
        return json.readTree(result.getResponse().getContentAsString());
    }

    private static byte[] createPngBytes() throws Exception {
        BufferedImage img = new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", baos);
        return baos.toByteArray();
    }
}
