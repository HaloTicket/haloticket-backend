package com.haloticket.event_service.interaction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.event_service.blog.entity.BlogPost;
import com.haloticket.event_service.blog.entity.BlogRevision;
import com.haloticket.event_service.blog.model.BlogModel;
import com.haloticket.event_service.blog.repository.BlogPostRepository;
import com.haloticket.event_service.blog.repository.BlogRevisionRepository;
import com.haloticket.event_service.organizer.service.OrganizerFollowerNotifications;
import com.haloticket.event_service.interaction.document.CommentDocument;
import com.haloticket.event_service.interaction.model.InteractionModel.CommentAuthorType;
import com.haloticket.event_service.interaction.model.InteractionModel.CommentStatus;
import com.haloticket.event_service.interaction.model.InteractionModel.CommentTargetType;
import com.haloticket.event_service.bootstrap.DataInitializer;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.entity.EventShowtime;
import com.haloticket.event_service.event.model.EventOrganizerStatus;
import com.haloticket.event_service.event.model.EventStatus;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.interaction.document.InteractionMediaDocument;
import com.haloticket.event_service.interaction.document.InteractionReportDocument;
import com.haloticket.event_service.interaction.document.InteractionRisk;
import com.haloticket.event_service.interaction.document.ReviewDocument;
import com.haloticket.event_service.interaction.model.InteractionModel.ReportReason;
import com.haloticket.event_service.interaction.model.InteractionModel.ReportStatus;
import com.haloticket.event_service.interaction.model.InteractionModel.ReportTargetType;
import com.haloticket.event_service.interaction.model.InteractionModel.ReviewStatus;
import com.haloticket.event_service.interaction.repository.InteractionMediaRepository;
import com.haloticket.event_service.interaction.repository.ReviewRepository;
import com.haloticket.event_service.member.entity.StaffAssignment;
import com.haloticket.event_service.member.model.StaffAssignmentStatus;
import com.haloticket.event_service.member.model.StaffRole;
import com.haloticket.event_service.member.repository.StaffAssignmentRepository;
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
import com.haloticket.event_service.shared.client.TicketAttendanceClient.UserAttendanceRecord;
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
import org.springframework.data.mongodb.core.index.IndexInfo;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Kiểm thử tích hợp Phase 2 (PostgreSQL H2 + MongoDB thật cục bộ với DB test tách biệt được dọn sạch sau test).
 */
@EnabledIfEnvironmentVariable(named = "INTERACTION_TEST_MONGODB_URI", matches = ".+")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:interactionp2;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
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
        "interaction.cache.enabled=false",
        "interaction.rate-limit.enabled=false",
        "interaction.notification.outbox-poll-ms=600000",
        "interaction.risk.worker-enabled=false",
        "spring.kafka.bootstrap-servers=127.0.0.1:1",
        "spring.kafka.listener.auto-startup=false",
        "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://issuer.example",
        "spring.security.oauth2.resourceserver.jwt.jwk-set-uri=https://issuer.example/jwks"
})
@AutoConfigureMockMvc
class InteractionMongoIntegrationTest {

    private static final String TEST_MONGO_DB = "haloticket_interaction_test_" + UUID.randomUUID().toString().replace("-", "");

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

    private final ObjectMapper json = new ObjectMapper();

    @Autowired MockMvc mvc;
    @Autowired JwtRoleConverter converter;
    @Autowired CallerIds callerIds;
    @Autowired MongoTemplate mongoTemplate;
    @Autowired EventOrganizerRepository organizers;
    @Autowired OrganizerMemberRepository organizerMembers;
    @Autowired EventRepository events;
    @Autowired StaffAssignmentRepository assignments;
    @Autowired BlogPostRepository blogPosts;
    @Autowired BlogRevisionRepository blogRevisions;
    @Autowired OrganizerFollowerNotifications followerNotifications;
    @Autowired ReviewRepository reviewRepository;

    @MockitoBean DataInitializer dataInitializer;
    @MockitoBean DatabaseSchemaInitializer schemaInitializer;
    @MockitoBean UserServiceClient users;
    @MockitoBean UserInternalServiceClient userInternalClient;
    @MockitoBean TicketAttendanceClient ticketAttendanceClient;

    private static MongoTemplate staticMongo;

    EventOrganizer orgA;
    EventOrganizer orgB;
    Event eventA;
    Event eventB;
    EventShowtime showtimeEnded;
    EventShowtime showtimeUpcoming;
    Event eventMultiShowtime;
    Event eventCancelled;
    BlogPost publishedBlogPost;

    @BeforeEach
    void setUp() {
        staticMongo = mongoTemplate;
        for (String col : mongoTemplate.getCollectionNames()) {
            mongoTemplate.dropCollection(col);
        }
        com.haloticket.event_service.interaction.config.InteractionMongoIndexInitializer.ensureIndexes(mongoTemplate);

        blogRevisions.deleteAll();
        blogPosts.deleteAll();
        assignments.deleteAll();
        events.deleteAll();
        organizerMembers.deleteAll();
        organizers.deleteAll();
        callerIds.clear();

        when(users.getOrganizerEligibility(anyString())).thenAnswer(call -> {
            String raw = call.getArgument(0, String.class).replaceFirst("^Bearer\\s+", "");
            String userId = "u-" + raw.replaceFirst("^kc-", "");
            return new OrganizerEligibilityResponse(true, userId, null, null);
        });

        when(userInternalClient.getUserById(anyString())).thenAnswer(call -> {
            String id = call.getArgument(0, String.class);
            return InternalUserResponse.builder()
                    .id(id).fullName("Name " + id).email(id + "@example.com").status("ACTIVE").build();
        });

        when(ticketAttendanceClient.getEventUserAttendance(anyString(), anyString()))
                .thenReturn(new AttendanceVerificationResponse(false, false, false, List.of()));
        when(ticketAttendanceClient.getUserAttendances(anyString())).thenReturn(List.of());

        orgA = organizers.save(EventOrganizer.builder()
                .userId("u-ownerA")
                .name("GenZania Entertainment")
                .slug("genzania-ent")
                .avatarUrl("https://cdn.example/gz.png")
                .verificationStatus(OrganizerVerificationStatus.VERIFIED)
                .status(EventOrganizerStatus.ACTIVE)
                .build());
        organizerMembers.save(OrganizerMember.builder()
                .organizerId(orgA.getId()).userId("u-ownerA")
                .role(OrganizerMemberRole.OWNER).membershipStatus(OrganizerMembershipStatus.ACTIVE).build());
        organizerMembers.save(OrganizerMember.builder()
                .organizerId(orgA.getId()).userId("u-revokedA")
                .role(OrganizerMemberRole.MANAGER).membershipStatus(OrganizerMembershipStatus.REVOKED).build());

        orgB = organizers.save(EventOrganizer.builder()
                .userId("u-ownerB")
                .name("Other Org B")
                .slug("other-org-b")
                .status(EventOrganizerStatus.ACTIVE)
                .build());
        organizerMembers.save(OrganizerMember.builder()
                .organizerId(orgB.getId()).userId("u-ownerB")
                .role(OrganizerMemberRole.OWNER).membershipStatus(OrganizerMembershipStatus.ACTIVE).build());

        eventA = events.save(Event.builder()
                .title("GenZania Season 1")
                .primaryOrganizerId(orgA.getId())
                .createdBy("u-ownerA")
                .eventStatus(EventStatus.LIVE)
                .isPrivate(false)
                .startTime(LocalDateTime.now().minusDays(2))
                .endTime(LocalDateTime.now().minusDays(1))
                .build());

        eventB = events.save(Event.builder()
                .title("GenZania Season 2")
                .primaryOrganizerId(orgA.getId())
                .createdBy("u-ownerA")
                .eventStatus(EventStatus.LIVE)
                .isPrivate(false)
                .startTime(LocalDateTime.now().minusDays(3))
                .endTime(LocalDateTime.now().minusDays(2))
                .build());

        eventMultiShowtime = events.save(Event.builder()
                .title("Multi Showtime Fest")
                .primaryOrganizerId(orgA.getId())
                .createdBy("u-ownerA")
                .eventStatus(EventStatus.LIVE)
                .isPrivate(false)
                .startTime(LocalDateTime.now().minusDays(1))
                .endTime(LocalDateTime.now().plusDays(5))
                .build());
        showtimeEnded = EventShowtime.builder()
                .event(eventMultiShowtime).name("Day 1")
                .startTime(LocalDateTime.now().minusHours(10))
                .endTime(LocalDateTime.now().minusHours(2))
                .build();
        showtimeUpcoming = EventShowtime.builder()
                .event(eventMultiShowtime).name("Day 2")
                .startTime(LocalDateTime.now().plusDays(2))
                .endTime(LocalDateTime.now().plusDays(2).plusHours(4))
                .build();
        eventMultiShowtime.setShowtimes(new ArrayList<>(List.of(showtimeEnded, showtimeUpcoming)));
        eventMultiShowtime = events.save(eventMultiShowtime);
        showtimeEnded = eventMultiShowtime.getShowtimes().get(0);
        showtimeUpcoming = eventMultiShowtime.getShowtimes().get(1);

        eventCancelled = events.save(Event.builder()
                .title("Cancelled Later")
                .primaryOrganizerId(orgA.getId())
                .createdBy("u-ownerA")
                .eventStatus(EventStatus.CANCELLED)
                .isPrivate(false)
                .startTime(LocalDateTime.now().minusDays(5))
                .endTime(LocalDateTime.now().minusDays(4))
                .build());

        BlogPost bp = new BlogPost();
        bp.setSlug("blog-test-1");
        bp.setAuthorId("u-ownerA");
        bp.setAuthorType(BlogModel.AuthorType.ORGANIZER);
        bp.setOrganizerId("u-ownerA");
        bp.setStatus(BlogModel.PostStatus.PUBLISHED);
        bp.setPublishedRevisionId("rev-1");
        publishedBlogPost = blogPosts.save(bp);
    }

    @AfterAll
    static void dropTestMongoDb() {
        if (staticMongo != null) {
            staticMongo.getDb().drop();
        }
    }

    private MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder request, String who) {
        if (who == null) return request;
        List<String> roles = who.startsWith("admin") ? List.of("ROLE_USER", "ROLE_ADMIN") : List.of("ROLE_USER");
        Jwt jwt = Jwt.withTokenValue("kc-" + who).header("alg", "none").subject("kc-" + who).claim("roles", roles).build();
        return request.with(authentication(converter.convert(jwt))).header("Authorization", "kc-" + who);
    }

    private JsonNode performJson(MockHttpServletRequestBuilder req, int expectedStatus) throws Exception {
        MvcResult result = mvc.perform(req).andExpect(status().is(expectedStatus)).andReturn();
        return json.readTree(result.getResponse().getContentAsString());
    }

    private void publishOrganizerArticleAt(LocalDateTime time) {
        BlogRevision revision = new BlogRevision();
        revision.setPostId(publishedBlogPost.getId());
        revision.setVersionNumber(1);
        revision.setTitle("Aurora Music Festival");
        revision.setContentJson("{\"type\":\"doc\",\"content\":[]}");
        revision.setCreatedBy("u-ownerA");
        revision.setStatus(BlogModel.RevisionStatus.APPROVED);
        revision = blogRevisions.save(revision);
        publishedBlogPost.setOrganizerProfileId(orgA.getId());
        publishedBlogPost.setPublishedRevisionId(revision.getId());
        publishedBlogPost.setPublishedAt(time);
        publishedBlogPost = blogPosts.save(publishedBlogPost);
    }

    @Test
    void commentModerationReturnsTheBlogTitleAndItsOwnerSeparatelyFromCommenter() throws Exception {
        publishOrganizerArticleAt(LocalDateTime.now());
        mongoTemplate.save(CommentDocument.builder().targetType(CommentTargetType.BLOG_POST)
                .targetId(publishedBlogPost.getId()).authorId("u-cust1").authorType(CommentAuthorType.USER)
                .status(CommentStatus.PUBLISHED).content("Great announcement").createdAt(java.time.Instant.now()).build());
        mvc.perform(as(get("/api/admin/interactions/comments").param("targetType", "BLOG_POST"), "admin1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].targetTitle").value("Aurora Music Festival"))
                .andExpect(jsonPath("$.items[0].targetSlug").value("blog-test-1"))
                .andExpect(jsonPath("$.items[0].targetOrganizerName").value("GenZania Entertainment"))
                .andExpect(jsonPath("$.items[0].targetAuthorName").value("Name u-ownerA"))
                .andExpect(jsonPath("$.items[0].authorName").value("Name u-cust1"));
    }

    @Test
    void creatorFollowIsPrivateAndQueuesOneNoticePerArticleAndSale() throws Exception {
        orgA.setProfileKind("ARTIST");
        organizers.save(orgA);
        mvc.perform(get("/api/organizers/directory")).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].profileKind").value("ARTIST"))
                .andExpect(jsonPath("$[0].slug").value("genzania-ent"));

        String followPath = "/api/organizers/genzania-ent/follow";
        mvc.perform(get(followPath)).andExpect(status().isUnauthorized());
        mvc.perform(as(put(followPath), "cust1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.following").value(true));
        mvc.perform(as(put(followPath), "cust1")).andExpect(status().isOk());
        mvc.perform(as(get(followPath), "cust2")).andExpect(status().isOk())
                .andExpect(jsonPath("$.following").value(false));

        LocalDateTime now = LocalDateTime.now();
        publishOrganizerArticleAt(now);
        Event sale = Event.builder().title("Public presale").createdBy("u-ownerB").primaryOrganizerId(orgB.getId())
                .organizers(new ArrayList<>(List.of(orgA)))
                .eventStatus(EventStatus.APPROVED).startTime(now.plusDays(2)).endTime(now.plusDays(2).plusHours(3))
                .saleStartTime(now.plusHours(3)).isPrivate(false).build();
        events.save(sale);
        events.save(Event.builder().title("Private sale").createdBy("u-ownerA").primaryOrganizerId(orgA.getId())
                .eventStatus(EventStatus.APPROVED).startTime(now.plusDays(2)).endTime(now.plusDays(2).plusHours(3))
                .saleStartTime(now.plusHours(3)).isPrivate(true).build());
        followerNotifications.queueUpdates();
        followerNotifications.queueUpdates();
        var outbox = mongoTemplate.getCollection("interaction_notification_outbox");
        assertThat(outbox.countDocuments(new org.bson.Document("recipientUserId", "u-cust1"))).isEqualTo(2);
        assertThat(outbox.countDocuments(new org.bson.Document("eventType", "FOLLOWED_POST_PUBLISHED"))).isEqualTo(1);
        assertThat(outbox.countDocuments(new org.bson.Document("eventType", "FOLLOWED_EVENT_SALE_UPCOMING"))).isEqualTo(1);

        mvc.perform(as(delete(followPath), "cust1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.following").value(false));
        mvc.perform(as(get(followPath), "cust1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.following").value(false));
    }

    private void mockEligibleAttendance(String eventId, String userId, String ticketId, String showtimeId, boolean free) {
        when(ticketAttendanceClient.getEventUserAttendance(eventId, userId))
                .thenReturn(new AttendanceVerificationResponse(true, true, false,
                        List.of(new CheckedInTicketRecord(ticketId, showtimeId, LocalDateTime.now().minusHours(3), "PRIMARY", free))));
    }

    @Test
    void mongoIndexesAreCreatedForAllInteractionCollections() {
        assertThat(mongoTemplate.indexOps("reviews").getIndexInfo().stream().map(IndexInfo::getName))
                .contains("uk_reviews_user_event", "idx_reviews_event_status_created",
                        "idx_reviews_organizer_status_created", "idx_reviews_event_status_rating",
                        "idx_reviews_user_created");
        assertThat(mongoTemplate.indexOps("review_replies").getIndexInfo().stream().map(IndexInfo::getName))
                .contains("uk_review_replies_review");
        assertThat(mongoTemplate.indexOps("comments").getIndexInfo().stream().map(IndexInfo::getName))
                .contains("idx_comments_target_status_created", "idx_comments_parent_created");
        assertThat(mongoTemplate.indexOps("rating_summaries").getIndexInfo().stream().map(IndexInfo::getName))
                .contains("uk_rating_summaries_target");
        assertThat(mongoTemplate.indexOps("interaction_reports").getIndexInfo().stream().map(IndexInfo::getName))
                .contains("idx_reports_status_created", "idx_reports_target_reporter");
        assertThat(mongoTemplate.indexOps("interaction_reactions").getIndexInfo().stream().map(IndexInfo::getName))
                .contains("uk_reactions_target_user_type");
    }

    @Test
    void adminReviewSortingAppliesBeforePagination() throws Exception {
        for (int index = 0; index < 2; index++) {
            var createdAt = java.time.Instant.parse("2026-01-01T00:00:00Z").plusSeconds(index);
            reviewRepository.save(ReviewDocument.builder()
                    .userId("sort-user-" + index)
                    .eventId(eventA.getId())
                    .rating(index == 0 ? 5 : 2)
                    .content(index == 0 ? "Bản cũ" : "Bản mới")
                    .status(ReviewStatus.PUBLISHED)
                    .createdAt(createdAt)
                    .updatedAt(createdAt)
                    .build());
        }

        mvc.perform(as(get("/api/admin/interactions/reviews")
                        .param("sortBy", "createdAt").param("sortDirection", "ASC")
                        .param("pageSize", "1"), "admin1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(2))
                .andExpect(jsonPath("$.items[0].content").value("Bản cũ"));

        mvc.perform(as(get("/api/admin/interactions/reviews")
                        .param("sortBy", "rating").param("sortDirection", "ASC")
                        .param("pageSize", "1"), "admin1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].rating").value(2));
    }

    @Test
    void adminReportGroupSortingKeepsLatestReportAsRepresentative() throws Exception {
        var createdAt = java.time.Instant.parse("2026-01-01T00:00:00Z");
        for (int index = 0; index < 3; index++) {
            mongoTemplate.save(InteractionReportDocument.builder()
                    .targetType(ReportTargetType.REVIEW)
                    .targetId(index < 2 ? "review-a" : "review-b")
                    .reporterId("reporter-" + index)
                    .status(ReportStatus.PENDING)
                    .reason(ReportReason.SPAM)
                    .createdAt(createdAt.plusSeconds(index))
                    .build());
        }

        mvc.perform(as(get("/api/admin/interactions/reports").param("sortDirection", "ASC")
                        .param("pageSize", "1"), "admin1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(2))
                .andExpect(jsonPath("$.items[0].targetId").value("review-a"))
                .andExpect(jsonPath("$.items[0].reporterId").value("reporter-1"))
                .andExpect(jsonPath("$.items[0].pendingGroupCount").value(2));
    }

    @Test
    void adminRiskFiltersAndSortsContentAndReportsBeforePagination() throws Exception {
        Instant createdAt = Instant.parse("2026-01-01T00:00:00Z");
        CommentDocument legacy = createRiskTestComment("Legacy", createdAt);
        CommentDocument high = createRiskTestComment("High", createdAt.plusSeconds(1));
        CommentDocument low = createRiskTestComment("Low", createdAt.plusSeconds(2));
        setCommentRisk(high.getId(), "assessment-high", 90, "HIGH");
        setCommentRisk(low.getId(), "assessment-low", 10, "LOW");

        for (String direction : List.of("ASC", "DESC")) {
            mvc.perform(as(get("/api/admin/interactions/comments")
                            .param("sortBy", "riskScore").param("sortDirection", direction).param("pageSize", "1"), "admin1"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.totalItems").value(3))
                    .andExpect(jsonPath("$.items[0].risk.risk_score").value("ASC".equals(direction) ? 10 : 90));
            mvc.perform(as(get("/api/admin/interactions/comments")
                            .param("sortBy", "riskScore").param("sortDirection", direction)
                            .param("pageSize", "1").param("page", "2"), "admin1"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[0].id").value(legacy.getId()));
        }
        mvc.perform(as(get("/api/admin/interactions/comments").param("risk", "HIGH"), "admin1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalItems").value(1))
                .andExpect(jsonPath("$.items[0].id").value(high.getId()));
        mvc.perform(as(get("/api/admin/interactions/comments").param("risk", "UNSCORED"), "admin1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalItems").value(1))
                .andExpect(jsonPath("$.items[0].id").value(legacy.getId()));
        mvc.perform(as(get("/api/admin/interactions/reports").param("risk", "invalid"), "admin1"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_RISK_FILTER"));

        JsonNode customerReport = performJson(as(post("/api/interactions/reports")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "targetType", "COMMENT", "targetId", high.getId(), "reason", "SPAM"))), "c1"), 201);
        assertThat(customerReport.has("risk")).isFalse();
        String reportId = customerReport.get("id").asText();
        mongoTemplate.save(InteractionReportDocument.builder().targetType(ReportTargetType.COMMENT)
                .targetId(high.getId()).reporterId("later-reporter").status(ReportStatus.RESOLVED)
                .reason(ReportReason.SPAM).createdAt(Instant.now().plusSeconds(10)).build());
        mongoTemplate.save(InteractionReportDocument.builder().targetType(ReportTargetType.COMMENT)
                .targetId(low.getId()).reporterId("reporter-low").status(ReportStatus.PENDING)
                .description("HIGH 99").reason(ReportReason.SPAM).createdAt(createdAt).build());

        mvc.perform(as(get("/api/admin/interactions/reports")
                        .param("sortBy", "riskScore").param("pageSize", "1"), "admin1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalItems").value(2))
                .andExpect(jsonPath("$.items[0].id").value(reportId))
                .andExpect(jsonPath("$.items[0].pendingGroupCount").value(1))
                .andExpect(jsonPath("$.items[0].risk.risk_score").value(90));
        mvc.perform(as(get("/api/admin/interactions/reports")
                        .param("grouped", "false").param("risk", " high ").param("pageSize", "1"), "admin1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalItems").value(2))
                .andExpect(jsonPath("$.items[0].targetId").value(high.getId()));
    }

    @Test
    void moderationAuditKeepsTheAssessmentUsedForTheAction() throws Exception {
        CommentDocument parent = createRiskTestComment("Question", Instant.now());
        setCommentRisk(parent.getId(), "parent-assessment", 15, "LOW");
        CommentDocument comment = createRiskTestComment("Reported comment", Instant.now());
        mongoTemplate.updateFirst(Query.query(Criteria.where("_id").is(comment.getId())),
                Update.update("parentId", parent.getId()), CommentDocument.class);
        setCommentRisk(comment.getId(), "original-assessment", 91, "HIGH");
        String detailUrl = "/api/admin/interactions/COMMENT/" + comment.getId();

        mvc.perform(as(patch(detailUrl + "/hide").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Confirmed spam\"}"), "admin1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.risk.risk_score").value(91))
                .andExpect(jsonPath("$.auditLogs[0].riskId").value("original-assessment"))
                .andExpect(jsonPath("$.auditLogs[0].riskScore").value(91))
                .andExpect(jsonPath("$.auditLogs[0].riskLevel").value("HIGH"));

        setCommentRisk(comment.getId(), "updated-assessment", 15, "LOW");
        mvc.perform(as(get(detailUrl + "/audit-logs"), "admin1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].riskId").value("original-assessment"))
                .andExpect(jsonPath("$[0].riskScore").value(91));

        mvc.perform(as(patch(detailUrl + "/restore").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Restored after correction\"}"), "admin1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.auditLogs[0].riskId").value("updated-assessment"));
        CommentDocument refreshedParent = mongoTemplate.findById(parent.getId(), CommentDocument.class);
        assertThat(refreshedParent.getReplyCount()).isEqualTo(1);
        assertThat(refreshedParent.getRisk().id()).isEqualTo("parent-assessment");
    }

    @Test
    void adminsCanQueueAndReviewAnInteractionRiskAlert() throws Exception {
        CommentDocument comment = createRiskTestComment("Risk alert", Instant.now());
        String riskUrl = "/api/admin/interactions/COMMENT/" + comment.getId() + "/risk";
        mvc.perform(as(post(riskUrl + "/rescan"), "c1")).andExpect(status().isForbidden());
        mvc.perform(as(post(riskUrl + "/rescan"), "admin1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("QUEUED"));

        setCommentRisk(comment.getId(), "alert-assessment", 91, "HIGH");
        mongoTemplate.updateFirst(Query.query(Criteria.where("_id").is(comment.getId())),
                Update.update("risk.alertStatus", "PENDING"), CommentDocument.class);
        mvc.perform(as(get("/api/admin/interactions/risk/alerts")
                        .param("targetType", "EVENT_QUESTION").param("reviewStatus", "PENDING"), "admin1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalItems").value(1))
                .andExpect(jsonPath("$.items[0].targetId").value(comment.getId()));

        mvc.perform(as(patch(riskUrl + "/alert-assessment/review"), "admin1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.alertStatus").value("REVIEWED"));
        assertThat(mongoTemplate.findById(comment.getId(), CommentDocument.class).getStatus())
                .isEqualTo(CommentStatus.PUBLISHED);
    }

    private CommentDocument createRiskTestComment(String content, Instant createdAt) {
        return mongoTemplate.save(CommentDocument.builder()
                .targetType(CommentTargetType.EVENT).targetId(eventA.getId()).authorType(CommentAuthorType.USER)
                .authorId("u-c2").status(CommentStatus.PUBLISHED).content(content).createdAt(createdAt).build());
    }

    private void setCommentRisk(String id, String assessmentId, int score, String level) {
        mongoTemplate.updateFirst(Query.query(Criteria.where("_id").is(id)),
                Update.update("risk", new InteractionRisk(assessmentId, "COMPLETE", score, level, true,
                        Instant.now(), null, null, null, null, null, null, null, 0)),
                CommentDocument.class);
    }

    @Test
    void adminReportSearchFiltersByContentReporterAndDateBeforePagination() throws Exception {
        var createdAt = java.time.LocalDate.of(2026, 6, 15).atTime(12, 0)
                .atZone(java.time.ZoneId.systemDefault()).toInstant();
        var matching = mongoTemplate.save(CommentDocument.builder()
                .status(CommentStatus.PUBLISHED).content("Review content about seating").build());
        var other = mongoTemplate.save(CommentDocument.builder()
                .status(CommentStatus.PUBLISHED).content("A separate report").build());
        mongoTemplate.save(InteractionReportDocument.builder().targetType(ReportTargetType.COMMENT)
                .targetId(matching.getId()).reporterId("matching-reporter").status(ReportStatus.PENDING)
                .reason(ReportReason.SPAM).createdAt(createdAt).build());
        mongoTemplate.save(InteractionReportDocument.builder().targetType(ReportTargetType.COMMENT)
                .targetId(other.getId()).reporterId("other-reporter").status(ReportStatus.RESOLVED)
                .reason(ReportReason.OTHER).createdAt(createdAt.plusSeconds(1)).build());

        for (String keyword : List.of("SEATING", "matching-reporter")) {
            mvc.perform(as(get("/api/admin/interactions/reports").param("keyword", keyword)
                            .param("dateFrom", "2026-06-15").param("dateTo", "2026-06-15").param("pageSize", "1"), "admin1"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.totalItems").value(1))
                    .andExpect(jsonPath("$.items[0].targetId").value(matching.getId()));
        }
        mvc.perform(as(get("/api/admin/interactions/reports").param("dateTo", "2026-06-14"), "admin1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalItems").value(0));
    }

    @Test
    void commentFiltersSearchBySentDateAndOrganizerReplyBeforePagination() throws Exception {
        var onDate = java.time.LocalDate.of(2026, 7, 15);
        var sentAt = onDate.atTime(12, 0).atZone(java.time.ZoneId.systemDefault()).toInstant();
        var question = mongoTemplate.save(CommentDocument.builder()
                .targetType(CommentTargetType.EVENT).targetId(eventA.getId()).authorType(CommentAuthorType.USER)
                .authorId("u-c1")
                .status(CommentStatus.PUBLISHED).content("Thời gian mở cửa?").createdAt(sentAt).build());
        var other = mongoTemplate.save(CommentDocument.builder()
                .targetType(CommentTargetType.EVENT).targetId(eventA.getId()).authorType(CommentAuthorType.USER)
                .authorId("u-c2")
                .status(CommentStatus.PUBLISHED).content("Có chỗ đỗ xe không?").createdAt(sentAt.minusSeconds(86400)).build());
        mongoTemplate.save(CommentDocument.builder().targetType(CommentTargetType.EVENT).targetId(eventA.getId())
                .parentId(question.getId()).authorType(CommentAuthorType.ORGANIZER)
                .status(CommentStatus.PUBLISHED).content("Mở cửa lúc 17h.").createdAt(sentAt.plusSeconds(1)).build());
        mongoTemplate.save(CommentDocument.builder().targetType(CommentTargetType.EVENT).targetId(eventA.getId())
                .parentId(other.getId()).authorType(CommentAuthorType.USER)
                .authorId("u-c1")
                .status(CommentStatus.PUBLISHED).content("Mình cũng muốn biết.").createdAt(sentAt.minusSeconds(86399)).build());

        mvc.perform(as(get("/api/admin/interactions/comments").param("dateFrom", onDate.toString())
                        .param("dateTo", onDate.toString()).param("keyword", "mở cửa"), "admin1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalItems").value(2));
        String organizerQuestions = "/api/organizer/events/" + eventA.getId() + "/questions";
        mvc.perform(as(get(organizerQuestions).param("answered", "true").param("dateFrom", onDate.toString())
                        .param("pageSize", "1"), "ownerA"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalItems").value(1))
                .andExpect(jsonPath("$.items[0].id").value(question.getId()));
        mvc.perform(as(get(organizerQuestions).param("answered", "false").param("pageSize", "1"), "ownerA"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalItems").value(1))
                .andExpect(jsonPath("$.items[0].id").value(other.getId()));
        mvc.perform(as(get(organizerQuestions).param("answered", "false").param("dateFrom", onDate.toString()), "ownerA"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalItems").value(0));
    }

    @Test
    void eligibilityEnforcesGuestTicketCheckinShowtimeFailClosedAndConflictOfInterest() throws Exception {
        // 1. Guest blocked (401)
        mvc.perform(post("/api/events/" + eventA.getId() + "/reviews")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rating\":5}"))
                .andExpect(status().isUnauthorized());

        // 2. No ticket -> REVIEW_NOT_ELIGIBLE
        mvc.perform(as(get("/api/events/" + eventA.getId() + "/review-eligibility"), "cust1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eligible").value(false))
                .andExpect(jsonPath("$.reasonCode").value("REVIEW_NOT_ELIGIBLE"));

        // 3. Owned ticket not checked in -> TICKET_NOT_CHECKED_IN
        when(ticketAttendanceClient.getEventUserAttendance(eventA.getId(), "u-cust2"))
                .thenReturn(new AttendanceVerificationResponse(true, false, false, List.of()));
        mvc.perform(as(get("/api/events/" + eventA.getId() + "/review-eligibility"), "cust2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eligible").value(false))
                .andExpect(jsonPath("$.reasonCode").value("TICKET_NOT_CHECKED_IN"));

        // 4. Checked in but showtime not ended -> SHOWTIME_NOT_ENDED
        when(ticketAttendanceClient.getEventUserAttendance(eventMultiShowtime.getId(), "u-cust3"))
                .thenReturn(new AttendanceVerificationResponse(true, true, false,
                        List.of(new CheckedInTicketRecord("t-up", showtimeUpcoming.getId(), LocalDateTime.now(), "PRIMARY", false))));
        mvc.perform(as(get("/api/events/" + eventMultiShowtime.getId() + "/review-eligibility"), "cust3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eligible").value(false))
                .andExpect(jsonPath("$.reasonCode").value("SHOWTIME_NOT_ENDED"));

        // 5. Multi-showtime: ended showtime IS eligible even when event overall endTime is in the future!
        mockEligibleAttendance(eventMultiShowtime.getId(), "u-cust4", "t-end", showtimeEnded.getId(), true);
        mvc.perform(as(get("/api/events/" + eventMultiShowtime.getId() + "/review-eligibility"), "cust4"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eligible").value(true));

        // 6. Fail-closed when attendance service unavailable (503)
        when(ticketAttendanceClient.getEventUserAttendance(eventA.getId(), "u-custDown"))
                .thenThrow(new RuntimeException("connection refused"));
        mvc.perform(as(post("/api/events/" + eventA.getId() + "/reviews")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rating\":5}"), "custDown"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("ATTENDANCE_VERIFICATION_UNAVAILABLE"));

        // 7. Conflict of interest: current owner and revoked org member both blocked even with ticket
        mockEligibleAttendance(eventA.getId(), "u-ownerA", "t-own", null, false);
        mockEligibleAttendance(eventA.getId(), "u-revokedA", "t-rev", null, false);
        mvc.perform(as(post("/api/events/" + eventA.getId() + "/reviews")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rating\":5}"), "ownerA"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("REVIEW_CONFLICT_OF_INTEREST"));
        mvc.perform(as(post("/api/events/" + eventA.getId() + "/reviews")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rating\":5}"), "revokedA"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("REVIEW_CONFLICT_OF_INTEREST"));

        // 8. Organizer of OTHER org B IS allowed when eligible
        mockEligibleAttendance(eventA.getId(), "u-ownerB", "t-orgB", null, false);
        mvc.perform(as(post("/api/events/" + eventA.getId() + "/reviews")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rating\":5,\"content\":\"Great event from peer org!\"}"), "ownerB"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.rating").value(5));

        // 9. Cancelled event with completed prior showtime attendance allowed
        when(ticketAttendanceClient.getEventUserAttendance(eventCancelled.getId(), "u-custCancel"))
                .thenReturn(new AttendanceVerificationResponse(true, true, false,
                        List.of(new CheckedInTicketRecord("t-c1", null, LocalDateTime.now().minusDays(5), "PRIMARY", false))));
        mvc.perform(as(post("/api/events/" + eventCancelled.getId() + "/reviews")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rating\":4,\"content\":\"Day 1 ran fine\"}"), "custCancel"))
                .andExpect(status().isCreated());
    }

    @Test
    void weightedOrganizerRatingSummaryCrudRestoreAndConcurrencyWorkEndToEnd() throws Exception {
        // Initially 0 reviews -> averageRating is null (NOT 0 or 5)
        mvc.perform(get("/api/events/" + eventA.getId() + "/rating-summary"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalReviews").value(0))
                .andExpect(jsonPath("$.averageRating").doesNotExist());

        // Event A: two 5-star reviews; Event B: one 2-star review => Organizer weighted avg = (5+5+2)/3 = 4.0 (not (5+2)/2 = 3.5)
        mockEligibleAttendance(eventA.getId(), "u-c1", "t-1", null, false);
        mockEligibleAttendance(eventA.getId(), "u-c2", "t-2", null, true);
        mockEligibleAttendance(eventB.getId(), "u-c3", "t-3", null, false);

        mongoTemplate.save(InteractionMediaDocument.builder()
                .ownerUserId("u-c1")
                .objectKey("reviews/img1.jpg")
                .publicUrl("https://cdn.example/reviews/img1.jpg")
                .mimeType("image/jpeg")
                .status("UPLOADED")
                .createdAt(java.time.Instant.now())
                .updatedAt(java.time.Instant.now())
                .build());

        JsonNode r1 = performJson(as(post("/api/events/" + eventA.getId() + "/reviews")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rating\":5,\"content\":\"Awesome\",\"media\":[{\"objectKey\":\"reviews/img1.jpg\",\"type\":\"IMAGE\"}]}"), "c1"), 201);
        String r1Id = r1.get("id").asText();

        performJson(as(post("/api/events/" + eventA.getId() + "/reviews")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rating\":5}"), "c2"), 201);

        performJson(as(post("/api/events/" + eventB.getId() + "/reviews")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rating\":2,\"content\":\"Sound issue\"}"), "c3"), 201);

        mvc.perform(get("/api/organizers/" + orgA.getSlug() + "/rating-summary"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalReviews").value(3))
                .andExpect(jsonPath("$.ratingSum").value(12))
                .andExpect(jsonPath("$.averageRating").value(4.0))
                .andExpect(jsonPath("$.positiveReviews").value(2));

        // Public API never exposes ticketId
        MvcResult pubList = mvc.perform(get("/api/events/" + eventA.getId() + "/reviews"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(2))
                .andReturn();
        assertThat(pubList.getResponse().getContentAsString()).doesNotContain("t-1", "t-2");

        // Edit rating on r1 from 5 -> 3 updates summaries: (3+5+2)/3 = 3.3
        performJson(as(patch("/api/reviews/" + r1Id)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rating\":3,\"content\":\"Updated review\"}"), "c1"), 200);

        mvc.perform(get("/api/events/" + eventA.getId() + "/rating-summary"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.averageRating").value(4.0));
        mvc.perform(get("/api/organizers/" + orgA.getId() + "/rating-summary"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.averageRating").value(3.3));

        // Delete r1 -> Event A has 1 review (5.0), then re-create restores soft-deleted doc without duplicate
        mvc.perform(as(delete("/api/reviews/" + r1Id), "c1")).andExpect(status().isNoContent());
        mvc.perform(get("/api/events/" + eventA.getId() + "/rating-summary"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalReviews").value(1))
                .andExpect(jsonPath("$.averageRating").value(5.0));

        JsonNode recreated = performJson(as(post("/api/events/" + eventA.getId() + "/reviews")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rating\":4,\"content\":\"Re-reviewed\"}"), "c1"), 201);
        assertThat(recreated.get("id").asText()).isEqualTo(r1Id);
        assertThat(reviewRepository.findAll()).hasSize(3);

        // Concurrent duplicate create for u-conc
        mockEligibleAttendance(eventA.getId(), "u-conc", "t-conc", null, false);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch gate = new CountDownLatch(1);
        List<Callable<Integer>> tasks = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            tasks.add(() -> {
                gate.await();
                return mvc.perform(as(post("/api/events/" + eventA.getId() + "/reviews")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"rating\":5}"), "conc"))
                        .andReturn().getResponse().getStatus();
            });
        }
        gate.countDown();
        List<Future<Integer>> futures = pool.invokeAll(tasks);
        List<Integer> codes = new ArrayList<>();
        for (Future<Integer> f : futures) codes.add(f.get());
        pool.shutdown();
        assertThat(codes.stream().filter(c -> c == 201).count()).isEqualTo(1);
        assertThat(codes.stream().filter(c -> c == 409).count()).isEqualTo(3);

        // Eligible events endpoint lists eventB for u-c1 if checked in
        when(ticketAttendanceClient.getUserAttendances("u-c1"))
                .thenReturn(List.of(
                        new UserAttendanceRecord(eventA.getId(), "t-1", null, LocalDateTime.now().minusDays(2)),
                        new UserAttendanceRecord(eventB.getId(), "t-b1", null, LocalDateTime.now().minusDays(2))
                ));
        mvc.perform(as(get("/api/me/reviews/eligible-events"), "c1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].eventId").value(eventB.getId()));
    }

    @Test
    void organizerReplyScopeModerationReportsAndCommentsWorkAsSpecified() throws Exception {
        mockEligibleAttendance(eventA.getId(), "u-c1", "t-1", null, false);
        mockEligibleAttendance(eventB.getId(), "u-c2", "t-2", null, false);

        JsonNode revA = performJson(as(post("/api/events/" + eventA.getId() + "/reviews")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rating\":1,\"content\":\"Very bad acoustics\"}"), "c1"), 201);
        String revAId = revA.get("id").asText();

        performJson(as(post("/api/events/" + eventB.getId() + "/reviews")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rating\":5,\"content\":\"Loved event B\"}"), "c2"), 201);

        // EventMember ONLY on Event A cannot see Event B reviews in /organizer/reviews
        assignments.save(StaffAssignment.builder()
                .event(eventA).userId("u-eventStaffA")
                .role(StaffRole.ADMIN).status(StaffAssignmentStatus.ACTIVE).build());
        mvc.perform(as(get("/api/organizer/reviews"), "eventStaffA"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(1))
                .andExpect(jsonPath("$.items[0].eventId").value(eventA.getId()));
        mvc.perform(as(get("/api/organizer/events/" + eventB.getId() + "/reviews"), "eventStaffA"))
                .andExpect(status().isForbidden());

        // Revoked organizer member loses access immediately
        mvc.perform(as(post("/api/organizer/reviews/" + revAId + "/reply")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Sorry\"}"), "revokedA"))
                .andExpect(status().isForbidden());

        // Authorized owner replies (1 reply max, duplicate -> 409, public hides authorId)
        JsonNode reply = performJson(as(post("/api/organizer/reviews/" + revAId + "/reply")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"Cảm ơn góp ý của bạn\"}"), "ownerA"), 201);
        assertThat(reply.get("organizerName").asText()).isEqualTo("GenZania Entertainment");
        assertThat(reply.has("authorId")).isFalse();

        mvc.perform(as(post("/api/organizer/reviews/" + revAId + "/reply")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Duplicate\"}"), "ownerA"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REPLY_ALREADY_EXISTS"));

        // Report does NOT auto-hide; duplicate pending report returns 409
        JsonNode report1 = performJson(as(post("/api/interactions/reports")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "targetType", "REVIEW",
                        "targetId", revAId,
                        "reason", "ABUSIVE_LANGUAGE",
                        "description", "Check this"
                ))), "ownerA"), 201);
        String report1Id = report1.get("id").asText();

        ReviewDocument stillPublished = reviewRepository.findById(revAId).orElseThrow();
        assertThat(stillPublished.getStatus().name()).isEqualTo("PUBLISHED");

        mvc.perform(as(post("/api/interactions/reports")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "targetType", "REVIEW",
                                "targetId", revAId,
                                "reason", "SPAM"
                        ))), "ownerA"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REPORT_ALREADY_EXISTS"));

        // Edit review increments version -> allows new report after edit
        performJson(as(patch("/api/reviews/" + revAId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"Edited bad content v2\"}"), "c1"), 200);
        mvc.perform(as(post("/api/interactions/reports")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "targetType", "REVIEW",
                                "targetId", revAId,
                                "reason", "INAPPROPRIATE_CONTENT"
                        ))), "ownerA"))
                .andExpect(status().isCreated());

        // Non-admin cannot resolve report or hide review
        mvc.perform(as(patch("/api/admin/interactions/REVIEW/" + revAId + "/hide")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Violation\"}"), "ownerA"))
                .andExpect(status().isForbidden());

        // Admin hides review via report resolution -> summary updates, audit log recorded
        performJson(as(post("/api/admin/reports/" + report1Id + "/resolve")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"action\":\"HIDE_CONTENT\",\"note\":\"Confirmed violation\",\"resolveAllForTarget\":true}"), "admin1"), 200);

        mvc.perform(get("/api/events/" + eventA.getId() + "/rating-summary"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalReviews").value(0))
                .andExpect(jsonPath("$.averageRating").doesNotExist());

        // User editing HIDDEN review must NOT auto-publish it!
        performJson(as(patch("/api/reviews/" + revAId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rating\":5,\"content\":\"Try to self-unhide\"}"), "c1"), 200);
        assertThat(reviewRepository.findById(revAId).orElseThrow().getStatus().name()).isEqualTo("HIDDEN");

        // Admin restores review -> summary restored to 5.0
        performJson(as(patch("/api/admin/interactions/REVIEW/" + revAId + "/restore")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"Edited properly\"}"), "admin1"), 200);
        mvc.perform(get("/api/events/" + eventA.getId() + "/rating-summary"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalReviews").value(1))
                .andExpect(jsonPath("$.averageRating").value(5.0));

        mvc.perform(as(get("/api/admin/interactions/REVIEW/" + revAId + "/audit-logs"), "admin1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));

        // Blog Comment & Event Q&A work without tickets and do not affect RatingSummary
        JsonNode blogComment = performJson(as(post("/api/comments")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "targetType", "BLOG_POST",
                        "targetId", publishedBlogPost.getId(),
                        "content", "Bài viết rất hữu ích!"
                ))), "guestWithAccount"), 201);
        assertThat(blogComment.get("authorType").asText()).isEqualTo("USER");

        mvc.perform(get("/api/blog/posts/" + publishedBlogPost.getId() + "/comments"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(1));

        String blogPath = "/api/blog/posts/" + publishedBlogPost.getId() + "/comments";
        String firstId = blogComment.get("id").asText();
        String secondId = performJson(as(post("/api/comments").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("targetType", "BLOG_POST", "targetId", publishedBlogPost.getId(),
                        "content", "Mình cũng thấy hữu ích."))), "c1"), 201).get("id").asText();
        String replyId = performJson(as(post("/api/comments").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("targetType", "BLOG_POST", "targetId", publishedBlogPost.getId(),
                        "parentId", firstId, "content", "Mình thích đoạn nói về chương trình."))), "c2"), 201).get("id").asText();
        String likePath = "/api/comments/" + replyId + "/like";
        mvc.perform(put(likePath)).andExpect(status().isUnauthorized());
        for (int i = 0; i < 2; i++) {
            mvc.perform(as(put(likePath), "c1")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.likeCount").value(1)).andExpect(jsonPath("$.liked").value(true));
        }
        mvc.perform(as(get(blogPath).param("sortBy", "oldest").param("pageSize", "1"), "c1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalItems").value(2))
                .andExpect(jsonPath("$.items[0].id").value(firstId))
                .andExpect(jsonPath("$.items[0].replies[0].likeCount").value(1))
                .andExpect(jsonPath("$.items[0].replies[0].viewerLiked").value(true));
        mvc.perform(get(blogPath).param("pageSize", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value(secondId));
        mvc.perform(as(delete(likePath), "c1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.likeCount").value(0)).andExpect(jsonPath("$.liked").value(false));

        JsonNode question = performJson(as(post("/api/comments")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "targetType", "EVENT",
                        "targetId", eventA.getId(),
                        "content", "Có gửi xe không ạ?"
                ))), "guestWithAccount"), 201);
        String qId = question.get("id").asText();
        mvc.perform(as(put("/api/comments/" + qId + "/like"), "c1")).andExpect(status().isNotFound());

        JsonNode qReply = performJson(as(post("/api/organizer/questions/" + qId + "/reply")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"Dạ có bãi giữ xe miễn phí ạ!\"}"), "ownerA"), 201);
        assertThat(qReply.get("authorType").asText()).isEqualTo("ORGANIZER");
        assertThat(qReply.get("organizerName").asText()).isEqualTo("GenZania Entertainment");

        mvc.perform(get("/api/events/" + eventA.getId() + "/questions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(1))
                .andExpect(jsonPath("$.items[0].replies.length()").value(1))
                .andExpect(jsonPath("$.items[0].replies[0].authorType").value("ORGANIZER"));
    }
}
