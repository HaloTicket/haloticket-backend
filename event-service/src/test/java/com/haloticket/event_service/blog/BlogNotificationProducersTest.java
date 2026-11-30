package com.haloticket.event_service.blog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.event_service.blog.entity.BlogNotificationOutbox;
import com.haloticket.event_service.blog.entity.BlogPost;
import com.haloticket.event_service.blog.entity.BlogRevision;
import com.haloticket.event_service.blog.entity.BlogTaxonomy.Category;
import com.haloticket.event_service.blog.model.BlogModel.AuthorType;
import com.haloticket.event_service.blog.model.BlogModel.PostStatus;
import com.haloticket.event_service.blog.repository.*;
import com.haloticket.event_service.blog.service.BlogNotificationOutboxPublisher;
import com.haloticket.event_service.bootstrap.DataInitializer;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.model.EventOrganizerStatus;
import com.haloticket.event_service.event.model.EventStatus;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.member.entity.StaffAssignment;
import com.haloticket.event_service.member.model.StaffAssignmentStatus;
import com.haloticket.event_service.member.model.StaffRole;
import com.haloticket.event_service.member.repository.StaffAssignmentRepository;
import com.haloticket.event_service.organizer.entity.OrganizerFollow;
import com.haloticket.event_service.organizer.entity.OrganizerMember;
import com.haloticket.event_service.organizer.model.OrganizerMemberRole;
import com.haloticket.event_service.organizer.model.OrganizerMembershipStatus;
import com.haloticket.event_service.organizer.repository.OrganizerMemberRepository;
import com.haloticket.event_service.shared.authz.CallerIds;
import com.haloticket.event_service.shared.client.OrganizerEligibilityResponse;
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
import org.springframework.http.MediaType;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@EnabledIfEnvironmentVariable(named = "INTERACTION_TEST_MONGODB_URI", matches = ".+")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:blogproducers;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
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
        "interaction.review-reminder.enabled=false",
        "spring.kafka.bootstrap-servers=127.0.0.1:1",
        "spring.kafka.listener.auto-startup=false",
        "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://issuer.example",
        "spring.security.oauth2.resourceserver.jwt.jwk-set-uri=https://issuer.example/jwks"
})
@AutoConfigureMockMvc
class BlogNotificationProducersTest {

    private static final String TEST_MONGO_DB = "haloticket_blog_prod_test_" + UUID.randomUUID().toString().replace("-", "");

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
    @Autowired BlogPostRepository posts;
    @Autowired BlogRevisionRepository revisions;
    @Autowired BlogRevisionTagRepository revisionTags;
    @Autowired BlogRevisionEventRepository revisionEvents;
    @Autowired BlogModerationLogRepository logs;
    @Autowired BlogCategoryRepository categories;
    @Autowired BlogNotificationOutboxRepository outbox;
    @Autowired BlogNotificationOutboxPublisher outboxPublisher;
    @Autowired EventRepository events;
    @Autowired EventOrganizerRepository organizers;
    @Autowired OrganizerMemberRepository organizerMembers;
    @Autowired StaffAssignmentRepository assignments;

    @MockitoBean DataInitializer dataInitializer;
    @MockitoBean DatabaseSchemaInitializer schemaInitializer;
    @MockitoBean UserServiceClient users;
    @MockitoBean KafkaTemplate<String, Object> kafkaTemplate;

    private static MongoTemplate staticMongo;
    private String catId;

    @BeforeEach
    void setUp() {
        staticMongo = mongoTemplate;
        mongoTemplate.dropCollection("organizer_follows");
        outbox.deleteAll();
        logs.deleteAll();
        revisionTags.deleteAll();
        revisionEvents.deleteAll();
        posts.deleteAll();
        revisions.deleteAll();
        assignments.deleteAll();
        events.deleteAll();
        organizerMembers.deleteAll();
        organizers.deleteAll();
        categories.deleteAll();
        callerIds.clear();

        when(users.getOrganizerEligibility(anyString())).thenAnswer(call -> {
            String subject = call.getArgument(0, String.class);
            String userId = "u-" + subject.replaceFirst("^kc-", "");
            return new OrganizerEligibilityResponse(subject.contains("org"), userId, null, null);
        });
        when(kafkaTemplate.send(anyString(), anyString(), any())).thenReturn(CompletableFuture.completedFuture(null));

        Category cat = new Category();
        cat.setName("News");
        cat.setSlug("news");
        cat.setDisplayOrder(1);
        catId = categories.save(cat).getId();
    }

    @AfterAll
    static void dropDb() {
        if (staticMongo != null) {
            staticMongo.getDb().drop();
        }
    }

    @Test
    void adminPublishedPostNotifiesBoundedAudienceOnlyWhenLinkedToEvents() throws Exception {
        EventOrganizer activeOrg = organizers.save(EventOrganizer.builder()
                .userId("u-orgOwner").name("Active Org").slug("active-org-" + UUID.randomUUID().toString().substring(0, 6))
                .status(EventOrganizerStatus.ACTIVE).build());
        organizerMembers.save(OrganizerMember.builder()
                .organizerId(activeOrg.getId()).userId("u-orgOwner")
                .role(OrganizerMemberRole.OWNER).membershipStatus(OrganizerMembershipStatus.ACTIVE).build());
        organizerMembers.save(OrganizerMember.builder()
                .organizerId(activeOrg.getId()).userId("u-orgManager")
                .role(OrganizerMemberRole.MANAGER).membershipStatus(OrganizerMembershipStatus.ACTIVE).build());
        organizerMembers.save(OrganizerMember.builder()
                .organizerId(activeOrg.getId()).userId("u-orgReadOnlyStaff")
                .role(OrganizerMemberRole.STAFF).membershipStatus(OrganizerMembershipStatus.ACTIVE).build());
        organizerMembers.save(OrganizerMember.builder()
                .organizerId(activeOrg.getId()).userId("u-orgRevoked")
                .role(OrganizerMemberRole.ADMIN).membershipStatus(OrganizerMembershipStatus.REVOKED).build());

        Event linkedEvent = events.save(Event.builder()
                .title("Summer Live").primaryOrganizerId(activeOrg.getId()).createdBy("u-orgOwner")
                .organizers(new ArrayList<>(List.of(activeOrg)))
                .eventStatus(EventStatus.LIVE).isPrivate(false)
                .startTime(LocalDateTime.now().plusDays(5)).endTime(LocalDateTime.now().plusDays(6)).build());

        assignments.save(StaffAssignment.builder()
                .event(linkedEvent).userId("u-eventAdmin").role(StaffRole.ADMIN).status(StaffAssignmentStatus.ACTIVE).build());
        assignments.save(StaffAssignment.builder()
                .event(linkedEvent).userId("u-checkinStaff").role(StaffRole.CHECKIN_STAFF).status(StaffAssignmentStatus.ACTIVE).build());
        assignments.save(StaffAssignment.builder()
                .event(linkedEvent).userId("u-revokedStaff").role(StaffRole.OWNER).status(StaffAssignmentStatus.REVOKED).build());

        // Followers (including actor admin who must be excluded, and an external follower)
        mongoTemplate.save(new OrganizerFollow(activeOrg.getId().length() + ":" + activeOrg.getId() + "u-follower1",
                activeOrg.getId(), "u-follower1", Instant.now().minusSeconds(60)));
        mongoTemplate.save(new OrganizerFollow(activeOrg.getId().length() + ":" + activeOrg.getId() + "u-admin-1",
                activeOrg.getId(), "u-admin-1", Instant.now().minusSeconds(60)));

        // 1. Admin post WITHOUT linked events -> must NOT spam anyone
        JsonNode unlinked = performJson(as(post("/api/admin/blog/posts")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "title", "Global Platform Notice",
                        "excerpt", "No linked events",
                        "content", Map.of("type", "doc", "content", List.of(
                                Map.of("type", "paragraph", "content", List.of(Map.of("type", "text", "text", "Hello world")))
                        )),
                        "categoryId", catId
                ))), "admin-1"), 201);
        performJson(as(post("/api/admin/blog/posts/" + unlinked.at("/data/id").asText() + "/publish")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "expectedRevisionId", unlinked.at("/data/latestRevision/id").asText(),
                        "expectedVersion", unlinked.at("/data/latestRevision/version").asLong()
                ))), "admin-1"), 200);
        assertThat(outbox.findAll()).isEmpty();

        // 2. Admin post WITH linked event -> notifies active relevant audience (excluding STAFF, CHECKIN_STAFF, REVOKED, actor)
        JsonNode linkedPost = performJson(as(post("/api/admin/blog/posts")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "title", "Summer Live Spotlight",
                        "excerpt", "Linked spotlight",
                        "content", Map.of("type", "doc", "content", List.of(
                                Map.of("type", "paragraph", "content", List.of(Map.of("type", "text", "text", "Event spotlight")))
                        )),
                        "categoryId", catId,
                        "relatedEventIds", List.of(linkedEvent.getId())
                ))), "admin-1"), 201);
        String postId = linkedPost.at("/data/id").asText();
        String slug = linkedPost.at("/data/slug").asText();
        String revId = linkedPost.at("/data/latestRevision/id").asText();
        long revVer = linkedPost.at("/data/latestRevision/version").asLong();

        performJson(as(post("/api/admin/blog/posts/" + postId + "/publish")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("expectedRevisionId", revId, "expectedVersion", revVer))), "admin-1"), 200);

        List<BlogNotificationOutbox> rows = outbox.findAll();
        assertThat(rows).hasSize(4);
        assertThat(rows).allSatisfy(row -> assertThat(row.getEventType()).isEqualTo("BLOG_PUBLISHED"));

        Set<String> recipients = new HashSet<>();
        for (BlogNotificationOutbox row : rows) {
            JsonNode payload = json.readTree(row.getPayload());
            String r = payload.path("recipientUserId").asText();
            recipients.add(r);
            assertThat(payload.path("eventId").asText()).isEqualTo("blog:PUBLISHED:" + postId + ":" + revId + ":" + r);
            assertThat(payload.path("postId").asText()).isEqualTo(postId);
            assertThat(payload.path("slug").asText()).isEqualTo(slug);
            assertThat(payload.path("postTitle").asText()).isEqualTo("Summer Live Spotlight");
            assertThat(payload.path("eventIdRef").asText()).isEqualTo(linkedEvent.getId());
            assertThat(payload.path("organizerId").asText()).isEqualTo(activeOrg.getId());
            assertThat(payload.path("organizerName").asText()).isEqualTo("Active Org");
            assertThat(payload.path("deepLink").asText()).isEqualTo("/blog/" + slug);
            assertThat(payload.path("actorId").asText()).isEqualTo("u-admin-1");
        }
        assertThat(recipients).containsExactlyInAnyOrder("u-orgOwner", "u-orgManager", "u-eventAdmin", "u-follower1");

        // Cap at 500 even if > 500 followers
        outbox.deleteAll();
        for (int i = 0; i < 520; i++) {
            String fId = "u-bulk-" + i;
            mongoTemplate.save(new OrganizerFollow(activeOrg.getId().length() + ":" + activeOrg.getId() + fId,
                    activeOrg.getId(), fId, Instant.now().minusSeconds(60)));
        }
        JsonNode capped = performJson(as(post("/api/admin/blog/posts")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "title", "Capped Spotlight",
                        "excerpt", "Cap check",
                        "content", Map.of("type", "doc", "content", List.of(
                                Map.of("type", "paragraph", "content", List.of(Map.of("type", "text", "text", "Capped content")))
                        )),
                        "categoryId", catId,
                        "relatedEventIds", List.of(linkedEvent.getId())
                ))), "admin-1"), 201);
        performJson(as(post("/api/admin/blog/posts/" + capped.at("/data/id").asText() + "/publish")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "expectedRevisionId", capped.at("/data/latestRevision/id").asText(),
                        "expectedVersion", capped.at("/data/latestRevision/version").asLong()
                ))), "admin-1"), 200);
        assertThat(outbox.findAll()).hasSize(500);
    }

    @Test
    void blogRestoreDistinctAuthorAndSelfUnpublishSuppressionWorkAsSpecified() throws Exception {
        EventOrganizer org = organizers.save(EventOrganizer.builder()
                .userId("u-org-owner").name("Org Owner Co").slug("org-owner-" + UUID.randomUUID().toString().substring(0, 6))
                .status(EventOrganizerStatus.ACTIVE).build());
        Event ev = events.save(Event.builder()
                .title("Org Event").primaryOrganizerId(org.getId()).createdBy("u-org-owner")
                .organizers(new ArrayList<>(List.of(org)))
                .eventStatus(EventStatus.LIVE).isPrivate(false)
                .startTime(LocalDateTime.now().plusDays(5)).endTime(LocalDateTime.now().plusDays(6)).build());
        assignments.save(StaffAssignment.builder()
                .event(ev).userId("u-org-owner").role(StaffRole.OWNER).status(StaffAssignmentStatus.ACTIVE).build());
        assignments.save(StaffAssignment.builder()
                .event(ev).userId("u-staff-author").role(StaffRole.ADMIN).status(StaffAssignmentStatus.ACTIVE).build());

        // Distinct author (u-staff-author) creates post under organizerId (u-org-owner)
        JsonNode created = performJson(as(post("/api/organizer/blog/posts")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "title", "Team Blog Post",
                        "excerpt", "Written by staff",
                        "content", Map.of("type", "doc", "content", List.of(
                                Map.of("type", "paragraph", "content", List.of(Map.of("type", "text", "text", "Body text")))
                        )),
                        "categoryId", catId,
                        "relatedEventIds", List.of(ev.getId())
                ))), "staff-author"), 201);
        String postId = created.at("/data/id").asText();
        String slug = created.at("/data/slug").asText();
        String revId = created.at("/data/latestRevision/id").asText();
        long revVer = created.at("/data/latestRevision/version").asLong();
        assertThat(created.at("/data/organizerId").asText()).isEqualTo("u-org-owner");
        assertThat(created.at("/data/authorId").asText()).isEqualTo("u-staff-author");

        JsonNode submitted = performJson(as(post("/api/organizer/blog/posts/" + postId + "/submit")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("expectedRevisionId", revId, "expectedVersion", revVer))), "staff-author"), 200);
        long pendingVer = submitted.at("/data/latestRevision/version").asLong();

        // Approve -> notifies BOTH u-org-owner (primary key) and u-staff-author (:authorId key)
        JsonNode approved = performJson(as(post("/api/admin/blog/moderation/" + revId + "/approve")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("expectedVersion", pendingVer))), "admin-1"), 200);
        long approvedVer = approved.at("/data/latestRevision/version").asLong();

        List<BlogNotificationOutbox> afterApprove = outbox.findAll().stream()
                .filter(o -> "BLOG_APPROVED".equals(o.getEventType())).toList();
        assertThat(afterApprove).hasSize(2);
        assertThat(afterApprove).extracting(BlogNotificationOutbox::getEventKey)
                .containsExactlyInAnyOrder(
                        "blog:APPROVED:" + revId + ":v1",
                        "blog:APPROVED:" + revId + ":v1:u-staff-author"
                );
        for (BlogNotificationOutbox row : afterApprove) {
            JsonNode payload = json.readTree(row.getPayload());
            assertThat(payload.path("organizerId").asText()).isEqualTo(org.getId());
            assertThat(payload.path("actorId").asText()).isEqualTo("u-admin-1");
        }

        // Organizer self-unpublish (without admin reason) -> MUST be suppressed
        int countBeforeSelfUnpublish = outbox.findAll().size();
        performJson(as(post("/api/organizer/blog/posts/" + postId + "/unpublish")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"), "staff-author"), 200);
        assertThat(outbox.findAll()).hasSize(countBeforeSelfUnpublish);

        // Admin restores unpublished post -> emits BLOG_RESTORED to both owner & distinct author
        performJson(as(post("/api/admin/blog/posts/" + postId + "/publish")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "expectedRevisionId", revId,
                        "expectedVersion", approvedVer,
                        "reason", "Reviewed and restored"
                ))), "admin-1"), 200);

        List<BlogNotificationOutbox> restoredRows = outbox.findAll().stream()
                .filter(o -> "BLOG_RESTORED".equals(o.getEventType())).toList();
        assertThat(restoredRows).hasSize(2);
        for (BlogNotificationOutbox row : restoredRows) {
            JsonNode payload = json.readTree(row.getPayload());
            assertThat(payload.path("reason").asText()).isEqualTo("Reviewed and restored");
            assertThat(payload.path("deepLink").asText()).isEqualTo("/blog/" + slug);
            assertThat(payload.path("manageDeepLink").asText()).isEqualTo("/organizer/my-posts");
            assertThat(payload.path("actorId").asText()).isEqualTo("u-admin-1");
            assertThat(payload.path("organizerId").asText()).isEqualTo(org.getId());
        }
        assertThat(restoredRows).extracting(o -> json.readTree(o.getPayload()).path("recipientUserId").asText())
                .containsExactlyInAnyOrder("u-org-owner", "u-staff-author");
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
}
