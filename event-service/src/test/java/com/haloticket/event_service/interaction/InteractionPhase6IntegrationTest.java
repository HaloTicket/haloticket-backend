package com.haloticket.event_service.interaction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.event_service.bootstrap.DataInitializer;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.entity.EventShowtime;
import com.haloticket.event_service.event.model.EventOrganizerStatus;
import com.haloticket.event_service.event.model.EventStatus;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.interaction.document.InteractionMediaDocument;
import com.haloticket.event_service.interaction.document.InteractionNotificationOutboxDocument;
import com.haloticket.event_service.interaction.repository.InteractionMediaRepository;
import com.haloticket.event_service.interaction.repository.InteractionNotificationOutboxRepository;
import com.haloticket.event_service.interaction.service.InteractionNotificationOutboxPublisher;
import com.haloticket.event_service.interaction.service.MediaServiceClient;
import com.haloticket.event_service.interaction.service.MediaServiceClient.InspectResult;
import com.haloticket.event_service.interaction.service.MediaServiceClient.PresignResult;
import com.haloticket.event_service.interaction.service.MediaServiceClient.UploadResult;
import com.haloticket.event_service.organizer.entity.OrganizerMember;
import com.haloticket.event_service.organizer.model.OrganizerMemberRole;
import com.haloticket.event_service.organizer.model.OrganizerMembershipStatus;
import com.haloticket.event_service.organizer.model.OrganizerVerificationStatus;
import com.haloticket.event_service.organizer.repository.OrganizerMemberRepository;
import com.haloticket.event_service.shared.authz.CallerIds;
import com.haloticket.event_service.shared.client.InternalUserResponse;
import com.haloticket.event_service.shared.client.OrganizerEligibilityResponse;
import com.haloticket.event_service.shared.client.TicketAttendanceClient;
import com.haloticket.event_service.shared.client.TicketAttendanceClient.AttendanceVerificationResponse;
import com.haloticket.event_service.shared.client.TicketAttendanceClient.CheckedInTicketRecord;
import com.haloticket.event_service.shared.client.UserInternalServiceClient;
import com.haloticket.event_service.shared.client.UserServiceClient;
import com.haloticket.event_service.shared.config.DatabaseSchemaInitializer;
import com.haloticket.event_service.shared.config.JwtRoleConverter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Kiểm thử tích hợp Phase 6: Presigned S3 & owner-bound review media, Kafka outbox & publisher,
 * Redis cache-aside + eviction và Redis rate limiting (HTTP 429).
 */
@EnabledIfEnvironmentVariable(named = "INTERACTION_TEST_MONGODB_URI", matches = ".+")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:interactionp6;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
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
        "blog.notification.outbox-poll-ms=600000",
        "interaction.cache.enabled=true",
        "interaction.rate-limit.enabled=true",
        "interaction.notification.outbox-poll-ms=600000",
        "spring.kafka.bootstrap-servers=127.0.0.1:1",
        "spring.kafka.listener.auto-startup=false",
        "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://issuer.example",
        "spring.security.oauth2.resourceserver.jwt.jwk-set-uri=https://issuer.example/jwks"
})
@AutoConfigureMockMvc
class InteractionPhase6IntegrationTest {

    private static final String TEST_MONGO_DB = "haloticket_interaction_p6_" + UUID.randomUUID().toString().replace("-", "");

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        String envUri = System.getenv("INTERACTION_TEST_MONGODB_URI");
        final String finalUri;
        if (envUri != null && !envUri.isBlank()) {
            String trimmed = envUri.trim();
            finalUri = trimmed.contains("?") ? trimmed : (trimmed.replaceAll("/$", "") + "/" + TEST_MONGO_DB + "?directConnection=true");
        } else {
            finalUri = "mongodb://localhost:27017/" + TEST_MONGO_DB + "?directConnection=true";
        }
        registry.add("spring.mongodb.uri", () -> finalUri);
        registry.add("spring.mongodb.database", () -> TEST_MONGO_DB);
        registry.add("interaction.mongo.initialize", () -> "true");
    }

    @Autowired MockMvc mockMvc;
    @Autowired MongoTemplate mongoTemplate;
    @Autowired EventRepository eventRepository;
    @Autowired EventOrganizerRepository organizerRepository;
    @Autowired OrganizerMemberRepository organizerMemberRepository;
    @Autowired InteractionMediaRepository interactionMediaRepository;
    @Autowired InteractionNotificationOutboxRepository outboxRepository;
    @Autowired InteractionNotificationOutboxPublisher outboxPublisher;
    @Autowired JwtRoleConverter converter;

    @MockitoBean DataInitializer dataInitializer;
    @MockitoBean DatabaseSchemaInitializer schemaInitializer;
    @MockitoBean UserServiceClient users;
    @MockitoBean UserInternalServiceClient userInternalClient;
    @MockitoBean TicketAttendanceClient ticketAttendanceClient;
    @MockitoBean MediaServiceClient mediaServiceClient;
    @MockitoBean KafkaTemplate<String, Object> kafkaTemplate;
    @MockitoBean StringRedisTemplate redisTemplate;
    @MockitoBean CallerIds callers;

    private static MongoTemplate staticMongo;
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, String> redisStore = new ConcurrentHashMap<>();

    private String organizerId;
    private String organizerOwnerId = "org-owner-p6";
    private String eventId;
    private String attendeeA = "cust-a-p6";
    private String attendeeB = "cust-b-p6";
    private String adminUser = "admin-p6";
    private byte[] validPngBytes;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        staticMongo = mongoTemplate;
        for (String col : List.of("reviews", "review_replies", "comments", "rating_summaries",
                "interaction_reports", "interaction_reactions", "moderation_logs", "review_revisions",
                "interaction_media", "interaction_notification_outbox")) {
            mongoTemplate.getCollection(col).drop();
        }
        com.haloticket.event_service.interaction.config.InteractionMongoIndexInitializer.ensureIndexes(mongoTemplate);
        redisStore.clear();

        BufferedImage img = new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream pngOut = new ByteArrayOutputStream();
        ImageIO.write(img, "png", pngOut);
        validPngBytes = pngOut.toByteArray();

        // Mock StringRedisTemplate using ConcurrentHashMap for deterministic cache & rate limit testing
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(anyString())).thenAnswer(inv -> redisStore.get(inv.<String>getArgument(0)));
        doAnswer(inv -> {
            redisStore.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(valueOps).set(anyString(), anyString(), any(Duration.class));
        when(valueOps.increment(anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            AtomicInteger res = new AtomicInteger();
            redisStore.compute(key, (k, existing) -> {
                int next = (existing == null ? 0 : Integer.parseInt(existing)) + 1;
                res.set(next);
                return String.valueOf(next);
            });
            return (long) res.get();
        });
        when(redisTemplate.delete(anyString())).thenAnswer(inv -> redisStore.remove(inv.<String>getArgument(0)) != null);

        when(callers.userId(anyString())).thenAnswer(inv -> {
            String header = inv.getArgument(0);
            if (header == null) return null;
            return header.replaceFirst("^kc-", "").replaceFirst("^Bearer\\s+", "").trim();
        });
        when(userInternalClient.getUserById(anyString())).thenAnswer(inv ->
                InternalUserResponse.builder().id(inv.getArgument(0)).fullName("User " + inv.getArgument(0)).build());
        when(users.getOrganizerEligibility(anyString())).thenAnswer(inv -> {
            String raw = inv.getArgument(0, String.class).replaceFirst("^Bearer\\s+", "");
            return new OrganizerEligibilityResponse(true, raw, null, null);
        });
        when(kafkaTemplate.send(anyString(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));

        organizerMemberRepository.deleteAll();
        eventRepository.deleteAll();

        EventOrganizer org = organizerRepository.save(EventOrganizer.builder()
                .name("Phase6 Concert BTC")
                .slug("phase6-btc-" + UUID.randomUUID().toString().substring(0, 6))
                .userId(organizerOwnerId)
                .status(EventOrganizerStatus.ACTIVE)
                .verificationStatus(OrganizerVerificationStatus.VERIFIED)
                .build());
        organizerId = org.getId();
        organizerMemberRepository.save(OrganizerMember.builder()
                .organizerId(organizerId)
                .userId(organizerOwnerId)
                .role(OrganizerMemberRole.OWNER)
                .membershipStatus(OrganizerMembershipStatus.ACTIVE)
                .build());

        Event ev = Event.builder()
                .title("Phase 6 Live Music")
                .createdBy(organizerOwnerId)
                .primaryOrganizerId(organizerId)
                .organizers(List.of(org))
                .eventStatus(EventStatus.LIVE)
                .isPrivate(false)
                .startTime(LocalDateTime.now().minusDays(2))
                .endTime(LocalDateTime.now().minusDays(1))
                .showtimes(new ArrayList<>())
                .build();
        ev.getShowtimes().add(EventShowtime.builder()
                .event(ev)
                .name("Night 1")
                .startTime(LocalDateTime.now().minusDays(2))
                .endTime(LocalDateTime.now().minusDays(1))
                .build());
        eventId = eventRepository.save(ev).getId();

        CheckedInTicketRecord att = new CheckedInTicketRecord(
                "tk-p6-1", "sh-1", LocalDateTime.now().minusDays(1), "PRIMARY", false);
        when(ticketAttendanceClient.getEventUserAttendance(eq(eventId), anyString()))
                .thenReturn(new AttendanceVerificationResponse(true, true, false, List.of(att)));
    }

    @AfterAll
    static void cleanUp() {
        if (staticMongo != null) {
            staticMongo.getDb().drop();
        }
    }

    private org.springframework.security.core.Authentication auth(String userId, String roleName) {
        String resolvedRole = "ADMIN".equals(roleName) ? "ROLE_ADMIN" : "ROLE_USER";
        Jwt jwt = Jwt.withTokenValue("tok-" + userId)
                .header("alg", "none")
                .subject(userId)
                .claim("roles", List.of(resolvedRole))
                .build();
        return converter.convert(jwt);
    }

    @Test
    void presignUploadAndOwnerBoundReviewMediaEnforcedAcrossUsers() throws Exception {
        String presignedKey = "reviews/" + attendeeA + "/presigned-1.png";
        when(mediaServiceClient.presign(anyString(), eq("image/png"), eq(2048L)))
                .thenReturn(new PresignResult(
                        presignedKey,
                        "https://s3.example/presigned-put",
                        "https://cdn.example/" + presignedKey,
                        Map.of("Content-Type", "image/png"),
                        600L,
                        "image/png"));

        MvcResult presignRes = mockMvc.perform(post("/api/reviews/media/presign")
                        .with(authentication(auth(attendeeA, "CUSTOMER")))
                        .header("Authorization", "kc-" + attendeeA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"contentType":"image/png","contentLength":2048}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.objectKey").value(presignedKey))
                .andExpect(jsonPath("$.uploadUrl").value("https://s3.example/presigned-put"))
                .andReturn();
        assertThat(interactionMediaRepository.findByObjectKey(presignedKey)).isPresent();

        // Spoofed/missing object must fail inspection with 422
        when(mediaServiceClient.inspect(presignedKey))
                .thenReturn(new InspectResult(true, presignedKey, null, 2048L, null, false, null, null));
        mockMvc.perform(post("/api/events/{eventId}/reviews", eventId)
                        .with(authentication(auth(attendeeA, "CUSTOMER")))
                        .header("Authorization", "kc-" + attendeeA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"rating":5,"content":"Tuyệt vời","media":[{"objectKey":"%s","type":"IMAGE"}]}
                                """.formatted(presignedKey)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("INVALID_REVIEW_MEDIA"));

        // Foreign user B cannot hijack User A's objectKey (403 MEDIA_ACCESS_DENIED)
        mockMvc.perform(post("/api/events/{eventId}/reviews", eventId)
                        .with(authentication(auth(attendeeB, "CUSTOMER")))
                        .header("Authorization", "kc-" + attendeeB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"rating":5,"content":"Hijack","media":[{"objectKey":"%s","type":"IMAGE"}]}
                                """.formatted(presignedKey)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MEDIA_ACCESS_DENIED"));

        // Untracked arbitrary key must be rejected (403 MEDIA_NOT_OWNED)
        mockMvc.perform(post("/api/events/{eventId}/reviews", eventId)
                        .with(authentication(auth(attendeeA, "CUSTOMER")))
                        .header("Authorization", "kc-" + attendeeA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"rating":5,"content":"Forged","media":[{"objectKey":"reviews/random/forged.jpg","type":"IMAGE"}]}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MEDIA_NOT_OWNED"));

        // Spoofed HTML bytes rejected by multipart upload
        MockMultipartFile evilHtml = new MockMultipartFile(
                "file", "evil.png", "image/png", "<html>xss</html>".getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(multipart("/api/reviews/media/upload")
                        .file(evilHtml)
                        .with(authentication(auth(attendeeA, "CUSTOMER")))
                        .header("Authorization", "kc-" + attendeeA))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("INVALID_REVIEW_MEDIA"));

        // Valid PNG multipart upload + verified presigned S3 object attach cleanly
        String uploadedKey = "reviews/" + attendeeA + "/uploaded-2.png";
        when(mediaServiceClient.upload(any(), anyString(), eq("image/png"), anyString()))
                .thenReturn(new UploadResult(uploadedKey, "https://cdn.example/" + uploadedKey));
        MockMultipartFile realPng = new MockMultipartFile("file", "photo.png", "image/png", validPngBytes);
        mockMvc.perform(multipart("/api/reviews/media/upload")
                        .file(realPng)
                        .with(authentication(auth(attendeeA, "CUSTOMER")))
                        .header("Authorization", "kc-" + attendeeA))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.objectKey").value(uploadedKey))
                .andExpect(jsonPath("$.url").value("https://cdn.example/" + uploadedKey));

        when(mediaServiceClient.inspect(presignedKey))
                .thenReturn(new InspectResult(true, presignedKey, "https://cdn.example/" + presignedKey,
                        (long) validPngBytes.length, "image/png", true, 10, 10));

        MvcResult created = mockMvc.perform(post("/api/events/{eventId}/reviews", eventId)
                        .with(authentication(auth(attendeeA, "CUSTOMER")))
                        .header("Authorization", "kc-" + attendeeA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"rating":5,"content":"Âm thanh quá đỉnh","media":[
                                  {"objectKey":"%s","type":"IMAGE"},
                                  {"objectKey":"%s","type":"IMAGE"}
                                ]}
                                """.formatted(presignedKey, uploadedKey)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.media.length()").value(2))
                .andExpect(jsonPath("$.media[0].url").value("https://cdn.example/" + presignedKey))
                .andReturn();

        String reviewId = json.readTree(created.getResponse().getContentAsString()).path("id").asText();
        InteractionMediaDocument boundDoc = interactionMediaRepository.findByObjectKey(presignedKey).orElseThrow();
        assertThat(boundDoc.getStatus()).isEqualTo("ATTACHED");
        assertThat(boundDoc.getAttachedReviewId()).isEqualTo(reviewId);
    }

    @Test
    void notificationsOutboxPublishesToKafkaAndCacheAndRateLimitsWorkEndToEnd() throws Exception {
        // 1. Review create -> cache populated on public summary -> mutated -> evicted & recomputed -> notification outbox
        MvcResult reviewRes = mockMvc.perform(post("/api/events/{eventId}/reviews", eventId)
                        .with(authentication(auth(attendeeA, "CUSTOMER")))
                        .header("Authorization", "kc-" + attendeeA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"rating":5,"content":"Sự kiện hay"}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String reviewId = json.readTree(reviewRes.getResponse().getContentAsString()).path("id").asText();

        mockMvc.perform(get("/api/events/{eventId}/rating-summary", eventId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalReviews").value(1))
                .andExpect(jsonPath("$.averageRating").value(5.0));
        assertThat(redisStore).containsKey("rating:event:" + eventId);

        mockMvc.perform(get("/api/events/{eventId}/reviews", eventId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1));
        assertThat(redisStore.keySet().stream().anyMatch(k -> k.startsWith("reviews:event:" + eventId))).isTrue();

        // Update rating -> summary cache evicted and updated
        mockMvc.perform(patch("/api/reviews/{id}", reviewId)
                        .with(authentication(auth(attendeeA, "CUSTOMER")))
                        .header("Authorization", "kc-" + attendeeA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"rating":3}
                                """))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/events/{eventId}/rating-summary", eventId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.averageRating").value(3.0));

        // 2. Organizer reply, Q&A question + reply, Report create, Admin hide review -> all enqueue Kafka outbox
        mockMvc.perform(post("/api/organizer/reviews/{reviewId}/reply", reviewId)
                        .with(authentication(auth(organizerOwnerId, "ORGANIZER")))
                        .header("Authorization", "kc-" + organizerOwnerId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"content":"Cảm ơn bạn rất nhiều"}
                                """))
                .andExpect(status().isCreated());

        MvcResult qRes = mockMvc.perform(post("/api/comments")
                        .with(authentication(auth(attendeeA, "CUSTOMER")))
                        .header("Authorization", "kc-" + attendeeA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"targetType":"EVENT","targetId":"%s","content":"Có bãi giữ xe không?"}
                                """.formatted(eventId)))
                .andExpect(status().isCreated())
                .andReturn();
        String questionId = json.readTree(qRes.getResponse().getContentAsString()).path("id").asText();

        mockMvc.perform(post("/api/organizer/questions/{id}/reply", questionId)
                        .with(authentication(auth(organizerOwnerId, "ORGANIZER")))
                        .header("Authorization", "kc-" + organizerOwnerId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"content":"Có hầm gửi xe B2 miễn phí"}
                                """))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/api/interactions/reports")
                        .with(authentication(auth(attendeeB, "CUSTOMER")))
                        .header("Authorization", "kc-" + attendeeB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"targetType":"REVIEW","targetId":"%s","reason":"SPAM","description":"Spam link"}
                                """.formatted(reviewId)))
                .andExpect(status().isCreated());

        mockMvc.perform(patch("/api/admin/interactions/REVIEW/{id}/hide", reviewId)
                        .with(authentication(auth(adminUser, "ADMIN")))
                        .header("Authorization", "kc-" + adminUser)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reason":"Vi phạm quy tắc cộng đồng"}
                                """))
                .andExpect(status().isOk());

        List<InteractionNotificationOutboxDocument> outboxDocs = outboxRepository.findAll();
        assertThat(outboxDocs).extracting(InteractionNotificationOutboxDocument::getEventType)
                .contains("REVIEW_CREATED", "REVIEW_REPLIED", "EVENT_QUESTION_CREATED",
                        "EVENT_QUESTION_REPLIED", "INTERACTION_REPORT_CREATED", "REVIEW_HIDDEN");

        int published = outboxPublisher.publishDue();
        assertThat(published).isEqualTo(outboxDocs.size());
        verify(kafkaTemplate, times(outboxDocs.size()))
                .send(eq(InteractionNotificationOutboxPublisher.DEFAULT_TOPIC), any(), any());
        assertThat(outboxPublisher.publishDue()).isZero();

        // 3. Rate limiting check on comment create (10/min allowed, 11th returns 429 RATE_LIMIT_EXCEEDED)
        for (int i = 0; i < 10; i++) {
            mockMvc.perform(post("/api/comments")
                            .with(authentication(auth(attendeeB, "CUSTOMER")))
                            .header("Authorization", "kc-" + attendeeB)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"targetType":"EVENT","targetId":"%s","content":"Câu hỏi số %d"}
                                    """.formatted(eventId, i)))
                    .andExpect(status().isCreated());
        }
        mockMvc.perform(post("/api/comments")
                        .with(authentication(auth(attendeeB, "CUSTOMER")))
                        .header("Authorization", "kc-" + attendeeB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"targetType":"EVENT","targetId":"%s","content":"Vượt giới hạn"}
                                """.formatted(eventId)))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"));
    }
}
