package com.haloticket.event_service.blog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.event_service.shared.authz.CallerIds;
import com.haloticket.event_service.blog.entity.BlogAuxiliary.Media;
import com.haloticket.event_service.blog.entity.BlogTaxonomy.Category;
import com.haloticket.event_service.blog.entity.BlogTaxonomy.Tag;
import com.haloticket.event_service.blog.model.BlogModel.MediaStatus;
import com.haloticket.event_service.blog.model.BlogModel.RiskStatus;
import com.haloticket.event_service.blog.repository.*;
import com.haloticket.event_service.blog.service.BlogRiskScanClient;
import com.haloticket.event_service.blog.service.BlogRiskService;
import com.haloticket.event_service.blog.service.BlogRiskWorker;
import com.haloticket.event_service.shared.client.UserServiceClient;
import com.haloticket.event_service.bootstrap.DataInitializer;
import com.haloticket.event_service.shared.config.DatabaseSchemaInitializer;
import com.haloticket.event_service.shared.config.JwtRoleConverter;
import com.haloticket.event_service.shared.client.InternalUserResponse;
import com.haloticket.event_service.shared.client.OrganizerEligibilityResponse;
import com.haloticket.event_service.shared.client.UserInternalServiceClient;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.member.entity.StaffAssignment;
import com.haloticket.event_service.event.model.EventStatus;
import com.haloticket.event_service.member.model.StaffAssignmentStatus;
import com.haloticket.event_service.member.model.StaffRole;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.member.repository.StaffAssignmentRepository;
import com.haloticket.event_service.organizer.entity.OrganizerMember;
import com.haloticket.event_service.organizer.model.OrganizerMemberRole;
import com.haloticket.event_service.organizer.model.OrganizerMembershipStatus;
import com.haloticket.event_service.organizer.repository.OrganizerMemberRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Kiểm thử tích hợp toàn luồng Blog trên H2 (MODE=PostgreSQL):
 * cô lập phiên bản đã duyệt khi có bản nháp/chờ duyệt/từ chối, chống tranh chấp đồng thời & request cũ (409),
 * quy tắc đọc công khai của Customer và kiểm soát media/taxonomy.
 */
@org.springframework.test.context.ActiveProfiles("h2test")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:blogworkflow;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "spring.sql.init.mode=never",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "blog.seed-default-categories=false",
        "blog.cache.enabled=false",
        "interaction.mongo.initialize=false",
        "blog.notification.outbox-poll-ms=600000",
        "blog.risk.worker-enabled=false",
        "spring.kafka.bootstrap-servers=127.0.0.1:1",
        "spring.kafka.listener.auto-startup=false",
        "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://issuer.example",
        "spring.security.oauth2.resourceserver.jwt.jwk-set-uri=https://issuer.example/jwks"
})
@AutoConfigureMockMvc
class BlogWorkflowAndIsolationTest {

    private final ObjectMapper json = new ObjectMapper();

    @Autowired MockMvc mvc;
    @Autowired JwtRoleConverter converter;
    @Autowired CallerIds callerIds;
    @Autowired EventRepository events;
    @Autowired StaffAssignmentRepository assignments;
    @Autowired EventOrganizerRepository organizers;
    @Autowired BlogPostRepository posts;
    @Autowired BlogRevisionRepository revisions;
    @Autowired BlogRevisionTagRepository revisionTags;
    @Autowired BlogRevisionEventRepository revisionEvents;
    @Autowired BlogModerationLogRepository logs;
    @Autowired BlogCategoryRepository categories;
    @Autowired BlogTagRepository tags;
    @Autowired BlogMediaRepository media;
    @Autowired BlogRiskRepository risks;
    @Autowired BlogRiskAttemptRepository riskAttempts;
    @Autowired BlogNotificationOutboxRepository notificationOutbox;
    @Autowired BlogRiskWorker riskWorker;
    @Autowired BlogRiskService riskJobs;

    @MockitoBean DataInitializer dataInitializer;
    @MockitoBean DatabaseSchemaInitializer schemaInitializer;
    @MockitoBean UserServiceClient users;
    @MockitoBean UserInternalServiceClient userInternalClient;
    @MockitoBean BlogRiskScanClient riskScanner;

    String catMusicId;
    String catNewsId;
    String tagLiveId;
    String tagIndieId;
    String eventLiveId;
    String eventPrivateId;
    String eventCancelledId;

    @Autowired OrganizerMemberRepository organizationMembers;

    @BeforeEach
    void setUp() {
        riskAttempts.deleteAll();
        risks.deleteAll();
        notificationOutbox.deleteAll();
        logs.deleteAll();
        revisionTags.deleteAll();
        revisionEvents.deleteAll();
        posts.deleteAll();
        revisions.deleteAll();
        media.deleteAll();
        tags.deleteAll();
        categories.deleteAll();
        assignments.deleteAll();
        events.deleteAll();
        organizers.deleteAll();
        organizationMembers.deleteAll();
        callerIds.clear();

        when(users.getOrganizerEligibility(anyString())).thenAnswer(call -> {
            String subject = call.getArgument(0, String.class);
            String userId = "u-" + subject.replaceFirst("^kc-", "");
            boolean eligible = subject.contains("org");
            return new OrganizerEligibilityResponse(eligible, userId, null, null);
        });

        Category music = new Category();
        music.setName("Âm nhạc");
        music.setSlug("am-nhac");
        music.setDisplayOrder(1);
        catMusicId = categories.save(music).getId();

        Category news = new Category();
        news.setName("Tin tức");
        news.setSlug("tin-tuc");
        news.setDisplayOrder(2);
        catNewsId = categories.save(news).getId();

        Tag live = new Tag();
        live.setName("Live Show");
        live.setSlug("live-show");
        tagLiveId = tags.save(live).getId();

        Tag indie = new Tag();
        indie.setName("Indie");
        indie.setSlug("indie");
        tagIndieId = tags.save(indie).getId();

        EventOrganizer defaultOrganizer = organizers.save(EventOrganizer.builder().userId("u-org-a")
                .name("BTC Sao Mai").avatarUrl("https://cdn.example/a.png").build());
        organizationMembers.save(OrganizerMember.builder().organizerId(defaultOrganizer.getId())
                .userId("u-org-a").role(OrganizerMemberRole.OWNER).build());

        eventLiveId = saveEvent("Đêm nhạc Live", EventStatus.LIVE, false, "u-org-a");
        eventPrivateId = saveEvent("Sự kiện nội bộ", EventStatus.LIVE, true, "u-org-a");
        eventCancelledId = saveEvent("Sự kiện đã hủy", EventStatus.CANCELLED, false, "u-org-a");
    }

    private String saveEvent(String title, EventStatus status, boolean isPrivate, String ownerId) {
        Event e = events.save(Event.builder().title(title).eventStatus(status).isPrivate(isPrivate).build());
        assignments.save(StaffAssignment.builder().event(e).userId(ownerId).role(StaffRole.OWNER).status(StaffAssignmentStatus.ACTIVE).build());
        return e.getId();
    }

    private MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder request, String who) {
        if (who == null) return request;
        List<String> roles = who.startsWith("admin") ? List.of("ROLE_USER", "ROLE_ADMIN") : List.of("ROLE_USER");
        Jwt jwt = Jwt.withTokenValue("kc-" + who).header("alg", "none").subject("kc-" + who).claim("roles", roles).build();
        return request.with(authentication(converter.convert(jwt))).header("Authorization", "kc-" + who);
    }

    private static Map<String, Object> doc(String text, String... eventCardIds) {
        List<Object> blocks = new java.util.ArrayList<>();
        blocks.add(Map.of("type", "paragraph", "content", List.of(Map.of("type", "text", "text", text))));
        for (String eventId : eventCardIds) {
            blocks.add(Map.of("type", "eventCard", "attrs", Map.of("eventId", eventId)));
        }
        return Map.of("type", "doc", "content", blocks);
    }

    @Test
    void publishedRevisionStaysIsolatedDuringPendingAndRejectedEditsAndSwapsOnlyOnApproval() throws Exception {
        // 1. BTC tạo bài nháp v1 liên kết cả sự kiện công khai, nội bộ và đã hủy
        JsonNode created = performJson(as(post("/api/organizer/blog/posts")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "title", "Đêm nhạc mùa thu bản 1",
                        "organizerProfileId", organizers.findByUserIdOrderByCreatedAtDesc("u-org-a").getFirst().getId(),
                        "excerpt", "Mô tả bản 1",
                        "content", doc("Nội dung bản một rất chi tiết", eventLiveId, eventPrivateId, eventCancelledId),
                        "categoryId", catMusicId,
                        "tagIds", List.of(tagLiveId),
                        "relatedEventIds", List.of(eventLiveId, eventPrivateId, eventCancelledId)
                ))), "org-a"), 201);

        String postId = created.at("/data/id").asText();
        String slug = created.at("/data/slug").asText();
        String rev1Id = created.at("/data/latestRevision/id").asText();
        long rev1Version = created.at("/data/latestRevision/version").asLong();

        // Trước khi duyệt, Customer không được thấy bài DRAFT
        mvc.perform(get("/api/blog/posts/" + slug)).andExpect(status().isNotFound());
        mvc.perform(get("/api/blog/posts")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.posts.length()").value(0));

        // 2. BTC gửi duyệt v1 -> vẫn ẩn với Customer
        JsonNode submitted1 = performJson(as(post("/api/organizer/blog/posts/" + postId + "/submit")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("expectedRevisionId", rev1Id, "expectedVersion", rev1Version))), "org-a"), 200);
        long rev1PendingVersion = submitted1.at("/data/latestRevision/version").asLong();
        assertThat(submitted1.at("/data/latestRevision/status").asText()).isEqualTo("PENDING_REVIEW");
        mvc.perform(as(get("/api/admin/blog/moderation").param("q", "mua thu").param("requestType", "NEW_POST")
                        .param("categoryId", catMusicId), "admin-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.content[0].organizerName").value("BTC Sao Mai"));
        when(userInternalClient.getUserById("u-org-a")).thenReturn(
                InternalUserResponse.builder().id("u-org-a").fullName("Trần Công Minh").build());
        mvc.perform(as(get("/api/admin/blog/moderation/" + rev1Id), "admin-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.submittedByName").value("Trần Công Minh"));
        mvc.perform(as(get("/api/admin/blog/moderation").param("requestType", "EDIT"), "admin-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(0));
        mvc.perform(get("/api/blog/posts/" + slug)).andExpect(status().isNotFound());

        // 3. Admin duyệt v1 -> bài công khai với v1 và lọc bỏ sự kiện private/cancelled
        JsonNode approved1 = performJson(as(post("/api/admin/blog/moderation/" + rev1Id + "/approve")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("expectedVersion", rev1PendingVersion))), "admin-1"), 200);
        assertThat(approved1.at("/data/status").asText()).isEqualTo("PUBLISHED");
        assertThat(approved1.at("/data/publishedRevisionId").asText()).isEqualTo(rev1Id);
        long rev1ApprovedVersion = approved1.at("/data/latestRevision/version").asLong();

        mvc.perform(get("/api/blog/posts/" + slug)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.title").value("Đêm nhạc mùa thu bản 1"))
                .andExpect(jsonPath("$.data.category.slug").value("am-nhac"))
                .andExpect(jsonPath("$.data.tags[0].slug").value("live-show"))
                .andExpect(jsonPath("$.data.author.name").value("BTC Sao Mai"))
                .andExpect(jsonPath("$.data.author.type").value("ORGANIZER"))
                .andExpect(jsonPath("$.data.author.organizerProfileId").value(
                        created.at("/data/organizerProfileId").asText()))
                .andExpect(jsonPath("$.data.isFeatured").value(false))
                .andExpect(jsonPath("$.data.relatedEventIds.length()").value(1))
                .andExpect(jsonPath("$.data.relatedEventIds[0]").value(eventLiveId))
                // Trong content chỉ giữ paragraph + eventCard của sự kiện LIVE
                .andExpect(jsonPath("$.data.content.content.length()").value(2));

        // 4. BTC chỉnh sửa bài đã xuất bản -> sinh v2 DRAFT, không đụng v1
        JsonNode draft2 = performJson(as(patch("/api/organizer/blog/posts/" + postId + "/draft")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "expectedRevisionId", rev1Id,
                        "expectedVersion", rev1ApprovedVersion,
                        "title", "Tiêu đề sửa nháp bản 2",
                        "excerpt", "Mô tả bản 2",
                        "content", doc("Nội dung bản hai chưa duyệt"),
                        "categoryId", catNewsId,
                        "tagIds", List.of(tagIndieId),
                        "relatedEventIds", List.of(eventLiveId)
                ))), "org-a"), 200);
        String rev2Id = draft2.at("/data/latestRevision/id").asText();
        long rev2Version = draft2.at("/data/latestRevision/version").asLong();
        assertThat(rev2Id).isNotEqualTo(rev1Id);
        assertThat(draft2.at("/data/latestRevision/versionNumber").asInt()).isEqualTo(2);
        assertThat(draft2.at("/data/publishedRevisionId").asText()).isEqualTo(rev1Id);

        // Customer vẫn đọc v1 khi v2 đang DRAFT
        mvc.perform(get("/api/blog/posts/" + slug)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.title").value("Đêm nhạc mùa thu bản 1"))
                .andExpect(jsonPath("$.data.category.slug").value("am-nhac"));

        // 5. BTC gửi duyệt v2 -> không được sửa v2 khi đang PENDING_REVIEW, Customer vẫn đọc v1
        JsonNode submitted2 = performJson(as(post("/api/organizer/blog/posts/" + postId + "/submit")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("expectedRevisionId", rev2Id, "expectedVersion", rev2Version))), "org-a"), 200);
        long rev2PendingVersion = submitted2.at("/data/latestRevision/version").asLong();
        assertThat(submitted2.at("/data/hasPendingRevision").asBoolean()).isTrue();

        mvc.perform(as(patch("/api/organizer/blog/posts/" + postId + "/draft")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "expectedRevisionId", rev2Id,
                        "expectedVersion", rev2PendingVersion,
                        "title", "Cố sửa khi chờ duyệt"
                ))), "org-a"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.data.code").value("BLOG_REVISION_PENDING"));

        mvc.perform(get("/api/blog/posts/" + slug)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.title").value("Đêm nhạc mùa thu bản 1"));

        // 6. Admin từ chối v2 không lý do -> 400; từ chối có lý do -> v2 REJECTED, Customer vẫn đọc v1 và không lộ rejectionReason
        mvc.perform(as(post("/api/admin/blog/moderation/" + rev2Id + "/reject")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("expectedVersion", rev2PendingVersion, "reason", "  "))), "admin-1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.code").value("BLOG_REASON_REQUIRED"));

        JsonNode rejected2 = performJson(as(post("/api/admin/blog/moderation/" + rev2Id + "/reject")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("expectedVersion", rev2PendingVersion, "reason", "Thiếu thông tin thời gian"))), "admin-1"), 200);
        long rev2RejectedVersion = rejected2.at("/data/latestRevision/version").asLong();
        assertThat(rejected2.at("/data/latestRevision/status").asText()).isEqualTo("REJECTED");
        assertThat(rejected2.at("/data/latestRevision/rejectionReason").asText()).isEqualTo("Thiếu thông tin thời gian");

        MvcResult publicAfterReject = mvc.perform(get("/api/blog/posts/" + slug)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.title").value("Đêm nhạc mùa thu bản 1"))
                .andReturn();
        assertThat(publicAfterReject.getResponse().getContentAsString()).doesNotContain("Thiếu thông tin thời gian");

        // 7. BTC tạo v3 từ bản bị từ chối -> gửi duyệt -> Admin duyệt v3 -> v1 thành SUPERSEDED, Customer đọc v3, slug giữ nguyên
        JsonNode draft3 = performJson(as(patch("/api/organizer/blog/posts/" + postId + "/draft")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "expectedRevisionId", rev2Id,
                        "expectedVersion", rev2RejectedVersion,
                        "title", "Đêm nhạc mùa thu bản 3 chuẩn"
                ))), "org-a"), 200);
        String rev3Id = draft3.at("/data/latestRevision/id").asText();
        long rev3Version = draft3.at("/data/latestRevision/version").asLong();

        JsonNode submitted3 = performJson(as(post("/api/organizer/blog/posts/" + postId + "/submit")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("expectedRevisionId", rev3Id, "expectedVersion", rev3Version))), "org-a"), 200);
        long rev3PendingVersion = submitted3.at("/data/latestRevision/version").asLong();

        performJson(as(post("/api/admin/blog/moderation/" + rev3Id + "/approve")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("expectedVersion", rev3PendingVersion))), "admin-1"), 200);

        assertThat(revisions.findById(rev1Id).orElseThrow().getStatus().name()).isEqualTo("SUPERSEDED");
        assertThat(revisions.findById(rev3Id).orElseThrow().getStatus().name()).isEqualTo("APPROVED");

        mvc.perform(get("/api/blog/posts/" + slug)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.slug").value(slug))
                .andExpect(jsonPath("$.data.title").value("Đêm nhạc mùa thu bản 3 chuẩn"))
                .andExpect(jsonPath("$.data.category.slug").value("tin-tuc"))
                .andExpect(jsonPath("$.data.tags[0].slug").value("indie"));
    }

    @Test
    void staleRequestsAndConcurrentModerationAreRejectedWithConflict() throws Exception {
        JsonNode created = performJson(as(post("/api/organizer/blog/posts")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "title", "Bài kiểm tra đồng thời",
                        "excerpt", "Mô tả ngắn",
                        "content", doc("Nội dung hợp lệ cho kiểm duyệt"),
                        "categoryId", catMusicId,
                        "tagIds", List.of(tagLiveId)
                ))), "org-a"), 201);
        String postId = created.at("/data/id").asText();
        String revId = created.at("/data/latestRevision/id").asText();
        long initialVersion = created.at("/data/latestRevision/version").asLong();

        // Thiếu expectedRevisionId/expectedVersion -> 400
        mvc.perform(as(patch("/api/organizer/blog/posts/" + postId + "/draft")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("title", "Thiếu version"))), "org-a"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.code").value("BLOG_EXPECTED_REQUIRED"));

        // Chỉ đổi tagIds cũng phải tăng @Version để request cũ bị 409
        JsonNode tagUpdated = performJson(as(patch("/api/organizer/blog/posts/" + postId + "/draft")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "expectedRevisionId", revId,
                        "expectedVersion", initialVersion,
                        "tagIds", List.of(tagLiveId, tagIndieId)
                ))), "org-a"), 200);
        long versionAfterTagEdit = tagUpdated.at("/data/latestRevision/version").asLong();
        assertThat(versionAfterTagEdit).isGreaterThan(initialVersion);

        // Gửi lại initialVersion đã cũ -> 409 BLOG_STALE_VERSION
        mvc.perform(as(patch("/api/organizer/blog/posts/" + postId + "/draft")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "expectedRevisionId", revId,
                        "expectedVersion", initialVersion,
                        "title", "Ghi đè bằng version cũ"
                ))), "org-a"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.data.code").value("BLOG_STALE_VERSION"));

        // Sai expectedRevisionId -> 409 BLOG_STALE_REVISION
        mvc.perform(as(post("/api/organizer/blog/posts/" + postId + "/submit")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "expectedRevisionId", "rev-khong-khop",
                        "expectedVersion", versionAfterTagEdit
                ))), "org-a"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.data.code").value("BLOG_STALE_REVISION"));

        // Gửi duyệt thành công, sau đó gửi duyệt lặp lại -> 409
        JsonNode submitted = performJson(as(post("/api/organizer/blog/posts/" + postId + "/submit")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "expectedRevisionId", revId,
                        "expectedVersion", versionAfterTagEdit
                ))), "org-a"), 200);
        long pendingVersion = submitted.at("/data/latestRevision/version").asLong();

        mvc.perform(as(post("/api/organizer/blog/posts/" + postId + "/submit")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "expectedRevisionId", revId,
                        "expectedVersion", pendingVersion
                ))), "org-a"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.data.code").value("BLOG_ALREADY_PENDING"));

        // Hai Admin xử lý đồng thời cùng một revision (approve vs reject): đúng 1 thành công (200), 1 bị 409
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<Integer> f1 = pool.submit(() -> {
                ready.countDown();
                start.await();
                return mvc.perform(as(post("/api/admin/blog/moderation/" + revId + "/approve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("expectedVersion", pendingVersion))), "admin-1"))
                        .andReturn().getResponse().getStatus();
            });
            Future<Integer> f2 = pool.submit(() -> {
                ready.countDown();
                start.await();
                return mvc.perform(as(post("/api/admin/blog/moderation/" + revId + "/reject")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("expectedVersion", pendingVersion, "reason", "Từ chối đồng thời"))), "admin-2"))
                        .andReturn().getResponse().getStatus();
            });
            ready.await();
            start.countDown();
            List<Integer> codes = List.of(f1.get(), f2.get());
            assertThat(codes).containsExactlyInAnyOrder(200, 409);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void publicReadGuardsAdminOfficialLifecycleMediaValidationAndTaxonomyProtection() throws Exception {
        // Media chưa READY hoặc không thuộc người upload phải bị chặn 422
        Media pendingMedia = new Media();
        pendingMedia.setObjectKey("blog/temp/raw.png");
        pendingMedia.setUploadedBy("u-admin-1");
        pendingMedia.setStatus(MediaStatus.PENDING);
        String pendingMediaId = media.save(pendingMedia).getId();

        mvc.perform(as(post("/api/admin/blog/posts")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "title", "Bài có ảnh chưa sẵn sàng",
                        "excerpt", "Mô tả",
                        "content", doc("Nội dung"),
                        "categoryId", catMusicId,
                        "coverMediaId", pendingMediaId
                ))), "admin-1"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.data.code").value("BLOG_MEDIA_INVALID"));

        // Admin tạo và xuất bản trực tiếp bài chính thức + đánh dấu nổi bật
        JsonNode official = performJson(as(post("/api/admin/blog/posts")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "title", "Thông báo chính thức HaloTicket",
                        "excerpt", "Cập nhật trải nghiệm mua vé",
                        "content", doc("Hướng dẫn săn vé nhanh và an toàn trên HaloTicket"),
                        "categoryId", catNewsId,
                        "tagIds", List.of(tagLiveId)
                ))), "admin-1"), 201);
        String postId = official.at("/data/id").asText();
        String slug = official.at("/data/slug").asText();
        String revId = official.at("/data/latestRevision/id").asText();
        long revVersion = official.at("/data/latestRevision/version").asLong();

        performJson(as(post("/api/admin/blog/posts/" + postId + "/publish")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("expectedRevisionId", revId, "expectedVersion", revVersion))), "admin-1"), 200);

        performJson(as(patch("/api/admin/blog/posts/" + postId + "/featured")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("featured", true, "featuredOrder", 1))), "admin-1"), 200);

        // Customer tìm kiếm tiếng Việt không dấu, lọc danh mục/tag và thấy bài nổi bật
        mvc.perform(get("/api/blog/posts").param("q", "san ve").param("category", "tin-tuc").param("tag", "live-show").param("sort", "latest"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.posts.length()").value(1))
                .andExpect(jsonPath("$.data.posts[0].slug").value(slug))
                .andExpect(jsonPath("$.data.posts[0].author.type").value("ADMIN"))
                .andExpect(jsonPath("$.data.posts[0].isFeatured").value(true))
                .andExpect(jsonPath("$.data.featured.length()").value(1));

        performJson(as(post("/api/admin/blog/posts").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("title", "Alpha"))), "admin-1"), 201);
        mvc.perform(as(get("/api/admin/blog/posts").param("sort", "title").param("direction", "asc").param("size", "1"), "admin-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(2))
                .andExpect(jsonPath("$.data.content[0].latestRevision.title").value("Alpha"))
                .andExpect(jsonPath("$.data.content[0].author.name").value("HaloTicket"));
        mvc.perform(as(get("/api/admin/blog/categories"), "admin-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[1].id").value(catNewsId))
                .andExpect(jsonPath("$.data[1].postCount").value(1))
                .andExpect(jsonPath("$.data[1].updatedAt").isNotEmpty());
        mvc.perform(as(post("/api/admin/blog/categories/" + catNewsId + "/move").param("direction", "up"), "admin-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(catNewsId));

        // Sort không hợp lệ -> 400
        mvc.perform(get("/api/blog/posts").param("sort", "random")).andExpect(status().isBadRequest());

        // Endpoint ghi dưới /api/blog/** không mở cho ẩn danh
        mvc.perform(post("/api/blog/posts").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());

        // Xóa danh mục, thẻ đang dùng và tiếp tục hiển thị bài với phân loại mặc định.
        mvc.perform(as(delete("/api/admin/blog/categories/" + catNewsId), "admin-1"))
                .andExpect(status().isOk());
        mvc.perform(as(delete("/api/admin/blog/tags/" + tagLiveId), "admin-1"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/blog/posts/" + slug)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.category.name").value("Khác"))
                .andExpect(jsonPath("$.data.tags[0].name").value("Khác"));
        mvc.perform(get("/api/blog/posts").param("category", "__other__").param("tag", "__other__"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.posts[0].slug").value(slug));

        // Admin ngừng công khai bắt buộc có lý do -> sau đó Customer nhận 404
        mvc.perform(as(post("/api/admin/blog/posts/" + postId + "/unpublish")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("reason", ""))), "admin-1"))
                .andExpect(status().isBadRequest());

        performJson(as(post("/api/admin/blog/posts/" + postId + "/unpublish")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("reason", "Cần cập nhật lại chính sách"))), "admin-1"), 200);

        mvc.perform(get("/api/blog/posts/" + slug)).andExpect(status().isNotFound());
    }

    @Test
    void adminCanDetachTermsFromOnePostAndRejectAnOutdatedVersion() throws Exception {
        var draft = performJson(as(post("/api/admin/blog/posts").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("title", "Bài thử gỡ phân loại", "excerpt", "Mô tả",
                        "content", doc("Nội dung"), "categoryId", catMusicId, "tagIds", List.of(tagLiveId)))), "admin-1"), 201);
        String postId = draft.at("/data/id").asText();
        String revisionId = draft.at("/data/latestRevision/id").asText();
        long version = draft.at("/data/latestRevision/version").asLong();
        String body = json.writeValueAsString(Map.of("expectedRevisionId", revisionId, "expectedVersion", version,
                "category", true, "tags", true));
        var requestUrl = "/api/admin/blog/posts/" + postId + "/taxonomy/detach";
        var detached = performJson(as(post(requestUrl).contentType(MediaType.APPLICATION_JSON).content(body), "admin-1"), 200);
        assertThat(detached.at("/data/latestRevision/categoryId").isMissingNode()).isTrue();
        assertThat(detached.at("/data/latestRevision/tagIds").size()).isZero();
        assertThat(tags.existsById(tagLiveId)).isTrue();
        assertThat(categories.existsById(catMusicId)).isTrue();
        mvc.perform(as(post(requestUrl).contentType(MediaType.APPLICATION_JSON).content(body), "admin-1"))
                .andExpect(status().isConflict());
        String publish = json.writeValueAsString(Map.of("expectedRevisionId", revisionId,
                "expectedVersion", detached.at("/data/latestRevision/version").asLong()));
        performJson(as(post("/api/admin/blog/posts/" + postId + "/publish").contentType(MediaType.APPLICATION_JSON)
                .content(publish), "admin-1"), 200);
        mvc.perform(get("/api/blog/posts/" + draft.at("/data/slug").asText())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.category.name").value("Khác"))
                .andExpect(jsonPath("$.data.tags[0].name").value("Khác"));
    }

    @Test
    void aProfilePostIsNoLongerManageableAfterRevokingTheMembership() throws Exception {
        EventOrganizer org = organizers.findByUserIdOrderByCreatedAtDesc("u-org-a").getFirst();
        JsonNode created = performJson(as(post("/api/organizer/blog/posts").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "title", "Organization-only post", "content", doc("Content"), "organizerProfileId", org.getId()))),
                "org-a"), 201);
        String id = created.at("/data/id").asText();
        OrganizerMember member = organizationMembers.findByOrganizerIdAndUserId(org.getId(), "u-org-a").orElseThrow();
        member.setMembershipStatus(OrganizerMembershipStatus.REVOKED);
        organizationMembers.save(member);

        mvc.perform(as(get("/api/organizer/blog/posts/" + id), "org-a")).andExpect(status().isNotFound());
        mvc.perform(as(get("/api/organizer/blog/posts"), "org-a")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(0));
    }

    @Test
    void organizerProfileResolutionAndAdminDateRangeFilteringWork() throws Exception {
        EventOrganizer chosenOrg = organizers.save(EventOrganizer.builder()
                .userId("u-org-a")
                .name("BTC Hoàng Hôn")
                .avatarUrl("https://cdn.example/sunset.png")
                .build());
        organizationMembers.save(OrganizerMember.builder().organizerId(chosenOrg.getId())
                .userId("u-org-a").role(OrganizerMemberRole.OWNER).build());
        EventOrganizer eventOrg = organizers.save(EventOrganizer.builder()
                .userId("u-org-other")
                .name("BTC Sự Kiện Riêng")
                .build());
        Event customEvent = events.save(Event.builder()
                .title("Lễ hội riêng")
                .eventStatus(EventStatus.LIVE)
                .organizers(List.of(eventOrg))
                .build());
        assignments.save(StaffAssignment.builder()
                .event(customEvent)
                .userId("u-org-a")
                .role(StaffRole.ADMIN)
                .status(StaffAssignmentStatus.ACTIVE)
                .build());

        // 1. Chọn sẵn organizerProfileId khi chưa liên kết sự kiện
        JsonNode createdExplicit = performJson(as(post("/api/organizer/blog/posts")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "title", "Bài chọn hồ sơ BTC",
                        "excerpt", "Mô tả",
                        "content", doc("Nội dung chi tiết"),
                        "organizerProfileId", chosenOrg.getId()
                ))), "org-a"), 201);
        assertThat(createdExplicit.at("/data/organizerProfileId").asText()).isEqualTo(chosenOrg.getId());
        assertThat(createdExplicit.at("/data/author/name").asText()).isEqualTo("BTC Hoàng Hôn");

        // 2. Không truyền organizerProfileId nhưng liên kết sự kiện -> tự lấy BTC của sự kiện
        JsonNode createdAutoEvent = performJson(as(post("/api/organizer/blog/posts")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "title", "Bài tự chọn BTC từ sự kiện",
                        "excerpt", "Mô tả",
                        "content", doc("Nội dung sự kiện"),
                        "relatedEventIds", List.of(customEvent.getId())
                ))), "org-a"), 201);
        assertThat(createdAutoEvent.at("/data/organizerProfileId").asText()).isEqualTo(eventOrg.getId());
        assertThat(createdAutoEvent.at("/data/author/name").asText()).isEqualTo("BTC Sự Kiện Riêng");

        String autoRevId = createdAutoEvent.at("/data/latestRevision/id").asText();
        long autoRevVersion = createdAutoEvent.at("/data/latestRevision/version").asLong();
        performJson(as(post("/api/organizer/blog/posts/" + createdAutoEvent.at("/data/id").asText() + "/submit")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("expectedRevisionId", autoRevId, "expectedVersion", autoRevVersion))), "org-a"), 200);

        // 3. Lọc theo khoảng ngày trên danh sách bài viết & hàng đợi kiểm duyệt, và tag trả về updatedAt
        String today = java.time.LocalDate.now().toString();
        String past = "2020-01-01";
        mvc.perform(as(get("/api/admin/blog/posts").param("fromDate", today).param("toDate", today), "admin-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(2));
        mvc.perform(as(get("/api/admin/blog/posts").param("fromDate", past).param("toDate", past), "admin-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(0));

        mvc.perform(as(get("/api/admin/blog/moderation").param("fromDate", today).param("toDate", today), "admin-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.content[0].organizerName").value("BTC Sự Kiện Riêng"));
        mvc.perform(as(get("/api/admin/blog/moderation").param("fromDate", past).param("toDate", past), "admin-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(0));

        mvc.perform(as(get("/api/admin/blog/tags"), "admin-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].updatedAt").isNotEmpty());
    }

    @Test
    void multiProfileOwnerCanSaveDraftAcrossOwnedProfilesWithoutFalse422WhileForeignEventRemainsBlocked() throws Exception {
        EventOrganizer firstOrg = organizers.save(EventOrganizer.builder()
                .userId("u-org-a")
                .name("BTC Hoàng Hôn")
                .build());
        organizationMembers.save(OrganizerMember.builder().organizerId(firstOrg.getId())
                .userId("u-org-a").role(OrganizerMemberRole.OWNER).build());
        EventOrganizer secondOrg = organizers.save(EventOrganizer.builder()
                .userId("u-org-a")
                .name("BTC Bình Minh")
                .build());
        organizationMembers.save(OrganizerMember.builder().organizerId(secondOrg.getId())
                .userId("u-org-a").role(OrganizerMemberRole.OWNER).build());
        Event secondEvent = events.save(Event.builder()
                .title("Sự kiện Bình Minh")
                .eventStatus(EventStatus.LIVE)
                .organizers(List.of(secondOrg))
                .build());

        EventOrganizer foreignOrg = organizers.save(EventOrganizer.builder()
                .userId("u-org-other")
                .name("BTC Ngoài Hệ Thống")
                .build());
        Event foreignEvent = events.save(Event.builder()
                .title("Sự kiện Ngoài")
                .eventStatus(EventStatus.LIVE)
                .organizers(List.of(foreignOrg))
                .build());
        assignments.save(StaffAssignment.builder()
                .event(foreignEvent)
                .userId("u-org-a")
                .role(StaffRole.ADMIN)
                .status(StaffAssignmentStatus.ACTIVE)
                .build());

        JsonNode created = performJson(as(post("/api/organizer/blog/posts")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "title", "Bài đăng chéo hồ sơ",
                        "excerpt", "Mô tả",
                        "content", doc("Nội dung ban đầu"),
                        "organizerProfileId", firstOrg.getId()
                ))), "org-a"), 201);
        String postId = created.at("/data/id").asText();
        String revId = created.at("/data/latestRevision/id").asText();
        long version = created.at("/data/latestRevision/version").asLong();

        // Chủ sở hữu quản lý cả firstOrg và secondOrg -> lưu nháp gắn sự kiện của secondOrg phải thành công (200)
        performJson(as(patch("/api/organizer/blog/posts/" + postId + "/draft")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "expectedRevisionId", revId,
                        "expectedVersion", version,
                        "title", "Bài đăng chéo hồ sơ đã cập nhật",
                        "organizerProfileId", firstOrg.getId(),
                        "relatedEventIds", List.of(secondEvent.getId())
                ))), "org-a"), 200);

        // Thành viên sự kiện ngoài (không quản lý foreignOrg) không được gán sự kiện ngoài vào hồ sơ firstOrg của mình
        mvc.perform(as(post("/api/organizer/blog/posts")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "title", "Bài gán sai BTC",
                        "content", doc("Nội dung"),
                        "organizerProfileId", firstOrg.getId(),
                        "relatedEventIds", List.of(foreignEvent.getId())
                ))), "org-a"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.data.code").value("BLOG_FIELD_INVALID"));
    }

    @Test
    void organizerCanCreateOrReuseTagButCustomerCannot() throws Exception {
        String path = "/api/organizer/blog/tags";
        String body = json.writeValueAsString(Map.of("name", "Nhạc Indie"));
        mvc.perform(as(post(path).contentType(MediaType.APPLICATION_JSON).content(body), "customer-1"))
                .andExpect(status().isForbidden());
        JsonNode first = performJson(as(post(path).contentType(MediaType.APPLICATION_JSON).content(body), "org-a"), 200);
        JsonNode again = performJson(as(post(path).contentType(MediaType.APPLICATION_JSON).content(body), "org-a"), 200);
        assertThat(first.at("/data/name").asText()).isEqualTo("Nhạc Indie");
        assertThat(again.at("/data/id").asText()).isEqualTo(first.at("/data/id").asText()).isNotBlank();
    }

    @Test
    void featuredPlacementRequiresAdminPublicationOrExplicitModerationApproval() throws Exception {
        String adminDraft = json.writeValueAsString(Map.of("title", "Nổi bật chính thức", "excerpt", "Giới thiệu bài",
                "content", doc("Nội dung bài nổi bật chính thức"), "featuredRequested", true));
        JsonNode official = performJson(as(post("/api/admin/blog/posts").contentType(MediaType.APPLICATION_JSON)
                .content(adminDraft), "admin-1"), 201).path("data");
        assertThat(official.path("featured").asBoolean()).isFalse();
        String officialCursor = json.writeValueAsString(Map.of("expectedRevisionId", official.at("/latestRevision/id").asText(),
                "expectedVersion", official.at("/latestRevision/version").asLong()));
        mvc.perform(as(post("/api/admin/blog/posts/" + official.path("id").asText() + "/publish")
                .contentType(MediaType.APPLICATION_JSON).content(officialCursor), "admin-1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.featured").value(true));

        for (boolean approveFeatured : List.of(false, true)) {
            String draft = json.writeValueAsString(Map.of("title", "Đề xuất nổi bật " + approveFeatured,
                    "excerpt", "Giới thiệu bài", "content", doc("Nội dung bài của Ban tổ chức"),
                    "featuredRequested", true));
            JsonNode organizer = performJson(as(post("/api/organizer/blog/posts").contentType(MediaType.APPLICATION_JSON)
                    .content(draft), "org-a"), 201).path("data");
            String revisionId = organizer.at("/latestRevision/id").asText();
            String cursor = json.writeValueAsString(Map.of("expectedRevisionId", revisionId,
                    "expectedVersion", organizer.at("/latestRevision/version").asLong()));
            JsonNode pending = performJson(as(post("/api/organizer/blog/posts/" + organizer.path("id").asText() + "/submit")
                    .contentType(MediaType.APPLICATION_JSON).content(cursor), "org-a"), 200).path("data");
            assertThat(pending.at("/latestRevision/featuredRequested").asBoolean()).isTrue();
            assertThat(pending.path("featured").asBoolean()).isFalse();
            mvc.perform(as(get("/api/admin/blog/moderation"), "admin-1")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.content[0].featuredRequested").value(true));
            String decision = json.writeValueAsString(Map.of("expectedVersion", pending.at("/latestRevision/version").asLong(),
                    "featured", approveFeatured));
            mvc.perform(as(post("/api/admin/blog/moderation/" + revisionId + "/approve")
                    .contentType(MediaType.APPLICATION_JSON).content(decision), "admin-1"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.featured").value(approveFeatured));
        }
        mvc.perform(get("/api/blog/posts")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.featured.length()").value(2));
    }

    @Test
    void scoresOnlySubmittedRevisionsAndRequiresAuditedHighRiskApproval() throws Exception {
        JsonNode draft = organizerDraft("Bài cần kiểm tra");
        String postId = draft.path("id").asText();
        String revisionId = draft.at("/latestRevision/id").asText();
        String riskPath = "/api/admin/blog/moderation/" + revisionId + "/risk";
        assertThat(risks.findById(revisionId)).isEmpty();
        mvc.perform(as(get(riskPath), "admin-1")).andExpect(status().isNotFound());
        mvc.perform(as(post(riskPath), "admin-1")).andExpect(status().isNotFound());

        JsonNode pending = submitOrganizerDraft(draft);
        mvc.perform(as(get(riskPath), "org-a")).andExpect(status().isForbidden());
        mvc.perform(as(post(riskPath), "org-a")).andExpect(status().isForbidden());
        mvc.perform(as(get(riskPath), "admin-1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("QUEUED"));
        mvc.perform(as(post(riskPath), "admin-1")).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("QUEUED"));

        when(riskScanner.scan(anyString())).thenReturn(riskResult("HIGH", 85, false));
        riskWorker.runOne();
        mvc.perform(as(get(riskPath), "admin-1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.revisionId").value(revisionId))
                .andExpect(jsonPath("$.data.status").value("COMPLETE"))
                .andExpect(jsonPath("$.data.risk_score").value(85))
                .andExpect(jsonPath("$.data.complete").value(false))
                .andExpect(jsonPath("$.data.stored").value(true))
                .andExpect(jsonPath("$.data.evaluated_checks[0].code").value("blog_suspicious_link"))
                .andExpect(jsonPath("$.data.evaluated_checks[0].weight").value(0))
                .andExpect(jsonPath("$.data.coverage.ai").value("failed"));

        mvc.perform(as(get("/api/admin/blog/moderation").param("riskLevel", "HIGH").param("sort", "risk"), "admin-1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.content[0].risk.risk_level").value("HIGH"))
                .andExpect(jsonPath("$.data.content[0].risk.coverage").doesNotExist());
        mvc.perform(as(get("/api/admin/blog/posts").param("riskStatus", "COMPLETE"), "admin-1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.content[0].risk.revisionId").value(revisionId));

        mvc.perform(as(post(riskPath), "admin-1")).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("QUEUED"))
                .andExpect(jsonPath("$.data.risk_level").value("HIGH"));
        String approval = "/api/admin/blog/moderation/" + revisionId + "/approve";
        long version = pending.at("/latestRevision/version").asLong();
        for (Map<String, Object> request : List.<Map<String, Object>>of(Map.of("expectedVersion", version),
                Map.of("expectedVersion", version, "confirmHighRisk", true, "overrideReason", " "),
                Map.of("expectedVersion", version, "confirmHighRisk", "true", "overrideReason", "Reviewed"),
                Map.of("expectedVersion", version, "confirmHighRisk", true, "overrideReason", 123))) {
            mvc.perform(as(post(approval).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(request)), "admin-1"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.data.code").value("BLOG_HIGH_RISK_CONFIRMATION_REQUIRED"));
        }
        JsonNode approved = performJson(as(post(approval).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("expectedVersion", version, "confirmHighRisk", true,
                        "overrideReason", "Đã kiểm tra nội dung thủ công"))), "admin-1"), 200).path("data");
        assertThat(approved.path("publishedRevisionId").asText()).isEqualTo(revisionId);
        riskWorker.runOne();
        var alert = notificationOutbox.findAll().stream().filter(event -> "BLOG_RISK_HIGH".equals(event.getEventType())).toList();
        assertThat(alert).hasSize(1);
        JsonNode alertPayload = json.readTree(alert.getFirst().getPayload());
        assertThat(alertPayload.path("recipientUserId").asText()).isEqualTo("ADMIN");
        assertThat(alertPayload.path("deepLink").asText()).isEqualTo("/admin/blog/moderation/" + revisionId);
        assertThat(riskAttempts.count()).isEqualTo(2);

        JsonNode edit = performJson(as(patch("/api/organizer/blog/posts/" + postId + "/draft").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("expectedRevisionId", revisionId,
                        "expectedVersion", approved.at("/latestRevision/version").asLong(),
                        "title", "Phiên bản nháp mới"))), "org-a"), 200).path("data");
        mvc.perform(as(get("/api/admin/blog/moderation/" + revisionId), "admin-1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.revision.id").value(revisionId))
                .andExpect(jsonPath("$.data.revision.status").value("APPROVED"))
                .andExpect(jsonPath("$.data.post.latestRevision.id").value(edit.at("/latestRevision/id").asText()));
        mvc.perform(as(get(riskPath), "admin-1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.revisionId").value(revisionId))
                .andExpect(jsonPath("$.data.risk_score").value(85));
        JsonNode adminAudit = performJson(as(get("/api/admin/blog/posts/" + postId + "/audit"), "admin-1"), 200).path("data");
        assertThat(adminAudit.valueStream().filter(row -> "APPROVE".equals(row.path("action").asText()))
                .map(row -> row.path("overrideReason").asText())).containsExactly("Đã kiểm tra nội dung thủ công");
        assertThat(adminAudit.valueStream().filter(row -> "RISK_COMPLETED".equals(row.path("action").asText()))
                .map(row -> row.path("riskScore").asInt())).containsExactly(85, 85);
        JsonNode organizerAudit = performJson(as(get("/api/organizer/blog/posts/" + postId + "/audit"), "org-a"), 200).path("data");
        assertThat(organizerAudit.valueStream()).noneMatch(row -> row.path("action").asText().startsWith("RISK_")
                || row.has("overrideReason") || row.has("riskScore"));
    }

    @Test
    void retriesReuseInputAndAdminRechecksUseCurrentLinkedFacts() throws Exception {
        Event event = events.findById(eventLiveId).orElseThrow();
        event.setLocationName("a".repeat(501));
        event.setAddress("b".repeat(1_001));
        events.save(event);
        JsonNode draft = organizerDraft("Bài gửi kiểm tra lại");
        String revisionId = draft.at("/latestRevision/id").asText();
        JsonNode pending = submitOrganizerDraft(draft);
        String riskPath = "/api/admin/blog/moderation/" + revisionId + "/risk";
        assertThat(riskJobs.claim(draft.path("id").asText(), revisionId, 90)).isNotNull();
        setScanDue(revisionId);
        riskWorker.runOne();
        mvc.perform(as(get(riskPath), "admin-1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("QUEUED"))
                .andExpect(jsonPath("$.data.errorCode").value("SCAN_LEASE_EXPIRED"));

        event = events.findById(eventLiveId).orElseThrow();
        event.setTitle("Tên sự kiện sau khi gửi bài");
        events.save(event);
        when(riskScanner.scan(anyString())).thenReturn(json.readTree("{}"));
        for (int index = 0; index < 2; index++) {
            setScanDue(revisionId);
            riskWorker.runOne();
        }
        mvc.perform(as(get(riskPath), "admin-1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.errorCode").value("SCAN_INVALID_RESPONSE"))
                .andExpect(jsonPath("$.data.risk_score").doesNotExist());
        assertThat(riskAttempts.findAll()).hasSize(3).allMatch(attempt -> attempt.getStatus() == RiskStatus.FAILED);

        mvc.perform(as(post("/api/admin/blog/posts/" + draft.path("id").asText() + "/taxonomy/detach")
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                        "expectedRevisionId", revisionId, "expectedVersion", pending.at("/latestRevision/version").asLong(),
                        "category", false, "tags", true))), "admin-1")).andExpect(status().isOk());
        mvc.perform(as(post(riskPath), "admin-1")).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("QUEUED"));
        when(riskScanner.scan(anyString())).thenReturn(riskResult("LOW", 0, true));
        riskWorker.runOne();
        var inputCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(riskScanner, org.mockito.Mockito.times(3)).scan(inputCaptor.capture());
        List<String> inputs = inputCaptor.getAllValues();
        assertThat(inputs.get(0)).isEqualTo(inputs.get(1)).isNotEqualTo(inputs.get(2));
        JsonNode input = json.readTree(inputs.getFirst());
        assertThat(input.path("revisionId").asText()).isEqualTo(revisionId);
        assertThat(input.at("/events/0/title").asText()).isEqualTo("Đêm nhạc Live");
        assertThat(input.at("/events/0/locationName").isNull()).isTrue();
        assertThat(input.at("/events/0/address").isNull()).isTrue();
        assertThat(input.at("/tags/0").asText()).isEqualTo("Live Show");
        assertThat(input.at("/content/type").asText()).isEqualTo("doc");
        JsonNode recheckInput = json.readTree(inputs.getLast());
        assertThat(recheckInput.at("/events/0/title").asText()).isEqualTo("Tên sự kiện sau khi gửi bài");
        assertThat(recheckInput.path("tags").isEmpty()).isTrue();
        assertThat(recheckInput.path("content")).isEqualTo(input.path("content"));
        mvc.perform(as(get(riskPath), "admin-1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("COMPLETE"))
                .andExpect(jsonPath("$.data.risk_score").value(0));
        assertThat(riskAttempts.findByRevisionIdAndAttemptNumber(revisionId, 1).orElseThrow().getScanInput())
                .isEqualTo(inputs.getFirst());
        assertThat(riskAttempts.count()).isEqualTo(4);
    }

    @Test
    void riskSortAndFiltersApplyBeforeAdminPagination() throws Exception {
        JsonNode high = submitOrganizerDraft(organizerDraft("Bài điểm cao"));
        when(riskScanner.scan(anyString())).thenReturn(riskResult("HIGH", 82, true));
        riskWorker.runOne();
        JsonNode low = submitOrganizerDraft(organizerDraft("Bài điểm thấp"));
        when(riskScanner.scan(anyString())).thenReturn(riskResult("LOW", 17, true));
        riskWorker.runOne();
        JsonNode queued = submitOrganizerDraft(organizerDraft("Bài đang chờ"));
        for (boolean descending : List.of(false, true)) {
            mvc.perform(as(get("/api/admin/blog/moderation").param("sort", "risk")
                    .param("direction", descending ? "desc" : "asc").param("page", "0").param("size", "1"), "admin-1"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.totalElements").value(3))
                    .andExpect(jsonPath("$.data.content[0].revisionId").value((descending ? high : low).at("/latestRevision/id").asText()));
            mvc.perform(as(get("/api/admin/blog/moderation").param("sort", "risk")
                    .param("direction", descending ? "desc" : "asc").param("page", "2").param("size", "1"), "admin-1"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.content[0].revisionId").value(queued.at("/latestRevision/id").asText()));
        }
        mvc.perform(as(get("/api/admin/blog/moderation").param("riskStatus", "QUEUED").param("size", "1"), "admin-1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.content[0].revisionId").value(queued.at("/latestRevision/id").asText()));
        mvc.perform(as(get("/api/admin/blog/posts").param("sort", "risk").param("direction", "asc").param("size", "1"), "admin-1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(3))
                .andExpect(jsonPath("$.data.content[0].risk.revisionId").value(low.at("/latestRevision/id").asText()));
        mvc.perform(as(get("/api/admin/blog/posts").param("sort", "risk").param("direction", "desc").param("size", "1"), "admin-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].risk.revisionId").value(high.at("/latestRevision/id").asText()));
    }

    private JsonNode riskResult(String level, int score, boolean fullCoverage) {
        String ai = fullCoverage ? "ran" : "failed";
        var result = json.createObjectNode().put("risk_level", level).put("risk_score", score)
                .put("complete", fullCoverage).put("ruleset_version", "5").put("ai_layer", ai);
        result.putObject("coverage").put("ai", ai);
        result.putArray("reason_items");
        result.putArray("reasons");
        result.putArray("evaluated_checks").addObject()
                .put("code", "blog_suspicious_link").put("layer", "SIGNAL")
                .put("status", "assessed").put("weight", 0).put("message", "Liên kết đáng ngờ");
        return result;
    }

    private void setScanDue(String revisionId) {
        var risk = risks.findById(revisionId).orElseThrow();
        risk.setDueAt(Instant.now().minusSeconds(1));
        risks.save(risk);
    }

    private JsonNode organizerDraft(String title) throws Exception {
        return performJson(as(post("/api/organizer/blog/posts").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("title", title, "excerpt", "Mô tả",
                        "content", doc("Nội dung bài kiểm tra"), "tagIds", List.of(tagLiveId),
                        "relatedEventIds", List.of(eventLiveId)))), "org-a"), 201).path("data");
    }

    private JsonNode submitOrganizerDraft(JsonNode draft) throws Exception {
        return performJson(as(post("/api/organizer/blog/posts/" + draft.path("id").asText() + "/submit")
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                        "expectedRevisionId", draft.at("/latestRevision/id").asText(),
                        "expectedVersion", draft.at("/latestRevision/version").asLong()))), "org-a"), 200).path("data");
    }

    private JsonNode performJson(MockHttpServletRequestBuilder request, int expectedStatus) throws Exception {
        MvcResult result = mvc.perform(request).andExpect(status().is(expectedStatus)).andReturn();
        return json.readTree(result.getResponse().getContentAsString());
    }
}
