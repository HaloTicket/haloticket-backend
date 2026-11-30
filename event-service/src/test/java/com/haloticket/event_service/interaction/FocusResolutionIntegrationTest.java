package com.haloticket.event_service.interaction;

import com.haloticket.event_service.blog.entity.BlogPost;
import com.haloticket.event_service.blog.entity.BlogRevision;
import com.haloticket.event_service.blog.model.BlogModel.AuthorType;
import com.haloticket.event_service.blog.model.BlogModel.PostStatus;
import com.haloticket.event_service.blog.model.BlogModel.RevisionStatus;
import com.haloticket.event_service.blog.repository.BlogPostRepository;
import com.haloticket.event_service.blog.repository.BlogRevisionRepository;
import com.haloticket.event_service.bootstrap.DataInitializer;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.model.EventOrganizerStatus;
import com.haloticket.event_service.event.model.EventStatus;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.interaction.config.InteractionMongoIndexInitializer;
import com.haloticket.event_service.interaction.document.CommentDocument;
import com.haloticket.event_service.interaction.document.ReviewDocument;
import com.haloticket.event_service.interaction.document.ReviewReplyDocument;
import com.haloticket.event_service.interaction.model.InteractionModel.CommentAuthorType;
import com.haloticket.event_service.interaction.model.InteractionModel.CommentStatus;
import com.haloticket.event_service.interaction.model.InteractionModel.CommentTargetType;
import com.haloticket.event_service.interaction.model.InteractionModel.ReplyStatus;
import com.haloticket.event_service.interaction.model.InteractionModel.ReviewStatus;
import com.haloticket.event_service.interaction.repository.CommentRepository;
import com.haloticket.event_service.interaction.repository.ReviewReplyRepository;
import com.haloticket.event_service.interaction.repository.ReviewRepository;
import com.haloticket.event_service.member.entity.StaffAssignment;
import com.haloticket.event_service.member.model.StaffAssignmentStatus;
import com.haloticket.event_service.member.model.StaffRole;
import com.haloticket.event_service.member.repository.StaffAssignmentRepository;
import com.haloticket.event_service.organizer.entity.OrganizerMember;
import com.haloticket.event_service.organizer.model.OrganizerMemberRole;
import com.haloticket.event_service.organizer.model.OrganizerMembershipStatus;
import com.haloticket.event_service.organizer.repository.OrganizerMemberRepository;
import com.haloticket.event_service.shared.authz.CallerIds;
import com.haloticket.event_service.shared.client.InternalUserResponse;
import com.haloticket.event_service.shared.client.OrganizerEligibilityResponse;
import com.haloticket.event_service.shared.client.TicketAttendanceClient;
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
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static org.hamcrest.Matchers.hasItem;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@EnabledIfEnvironmentVariable(named = "INTERACTION_TEST_MONGODB_URI", matches = ".+")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:focusres;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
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
        "interaction.rate-limit.enabled=false",
        "interaction.notification.outbox-poll-ms=600000",
        "interaction.review-reminder.enabled=false",
        "spring.kafka.bootstrap-servers=127.0.0.1:1",
        "spring.kafka.listener.auto-startup=false",
        "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://issuer.example",
        "spring.security.oauth2.resourceserver.jwt.jwk-set-uri=https://issuer.example/jwks"
})
@AutoConfigureMockMvc
class FocusResolutionIntegrationTest {

    private static final String TEST_MONGO_DB = "haloticket_focus_test_" + UUID.randomUUID().toString().replace("-", "");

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
    @Autowired JwtRoleConverter converter;
    @Autowired EventOrganizerRepository organizers;
    @Autowired OrganizerMemberRepository organizerMembers;
    @Autowired EventRepository events;
    @Autowired StaffAssignmentRepository assignments;
    @Autowired BlogPostRepository blogPosts;
    @Autowired BlogRevisionRepository blogRevisions;
    @Autowired CommentRepository commentRepository;
    @Autowired ReviewRepository reviewRepository;
    @Autowired ReviewReplyRepository replyRepository;

    @MockitoBean DataInitializer dataInitializer;
    @MockitoBean DatabaseSchemaInitializer schemaInitializer;
    @MockitoBean UserServiceClient users;
    @MockitoBean UserInternalServiceClient userInternalClient;
    @MockitoBean TicketAttendanceClient ticketAttendanceClient;
    @MockitoBean StringRedisTemplate redisTemplate;
    @MockitoBean CallerIds callers;

    private static MongoTemplate staticMongo;
    private final Map<String, String> redisStore = new ConcurrentHashMap<>();

    private EventOrganizer orgA;
    private Event eventA;
    private Event eventB;
    private BlogPost postA;
    private BlogPost postB;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        staticMongo = mongoTemplate;
        for (String col : List.of("reviews", "review_replies", "comments", "rating_summaries",
                "interaction_reports", "interaction_reactions", "moderation_logs", "review_revisions",
                "interaction_media", "interaction_notification_outbox")) {
            mongoTemplate.dropCollection(col);
        }
        InteractionMongoIndexInitializer.ensureIndexes(mongoTemplate);
        redisStore.clear();

        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenAnswer(inv -> redisStore.get(inv.<String>getArgument(0)));
        doAnswer(inv -> {
            redisStore.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(ops).set(anyString(), anyString(), any(Duration.class));

        blogRevisions.deleteAll();
        blogPosts.deleteAll();
        assignments.deleteAll();
        events.deleteAll();
        organizerMembers.deleteAll();
        organizers.deleteAll();

        when(callers.userId(anyString())).thenAnswer(inv -> {
            String h = inv.getArgument(0);
            return h == null ? null : h.replaceFirst("^kc-", "").replaceFirst("^Bearer\\s+", "").trim();
        });
        when(userInternalClient.getUserById(anyString())).thenAnswer(inv ->
                InternalUserResponse.builder().id(inv.getArgument(0)).fullName("User " + inv.getArgument(0)).build());
        when(users.getOrganizerEligibility(anyString())).thenAnswer(inv ->
                new OrganizerEligibilityResponse(true, inv.getArgument(0, String.class).replaceFirst("^Bearer\\s+", ""), null, null));

        orgA = organizers.save(EventOrganizer.builder()
                .userId("u-ownerA").name("Org A").slug("org-a-" + UUID.randomUUID().toString().substring(0, 6))
                .status(EventOrganizerStatus.ACTIVE).build());
        organizerMembers.save(OrganizerMember.builder()
                .organizerId(orgA.getId()).userId("u-ownerA")
                .role(OrganizerMemberRole.OWNER).membershipStatus(OrganizerMembershipStatus.ACTIVE).build());

        eventA = events.save(Event.builder()
                .title("Event A").primaryOrganizerId(orgA.getId()).organizers(new ArrayList<>(List.of(orgA)))
                .createdBy("u-ownerA").eventStatus(EventStatus.LIVE).isPrivate(false)
                .startTime(LocalDateTime.now().minusDays(2)).endTime(LocalDateTime.now().minusDays(1)).build());
        eventB = events.save(Event.builder()
                .title("Event B").primaryOrganizerId(orgA.getId()).organizers(new ArrayList<>(List.of(orgA)))
                .createdBy("u-ownerA").eventStatus(EventStatus.LIVE).isPrivate(false)
                .startTime(LocalDateTime.now().minusDays(2)).endTime(LocalDateTime.now().minusDays(1)).build());
        assignments.save(StaffAssignment.builder()
                .event(eventA).userId("u-revoked").role(StaffRole.MANAGER).status(StaffAssignmentStatus.REVOKED).build());

        postA = savePublishedPost("post-a");
        postB = savePublishedPost("post-b");
    }

    @AfterAll
    static void dropDb() {
        if (staticMongo != null) {
            staticMongo.getDb().drop();
        }
    }

    @Test
    void blogCommentsAndEventQuestionsResolveExactPageForRootReplyAndRejectInvalidTargets() throws Exception {
        Instant base = Instant.parse("2026-11-01T10:00:00Z");
        List<CommentDocument> blogRoots = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            blogRoots.add(commentRepository.save(CommentDocument.builder()
                    .targetType(CommentTargetType.BLOG_POST).targetId(postA.getId())
                    .authorId("u-" + i).authorType(CommentAuthorType.USER)
                    .content("Blog comment " + i).status(CommentStatus.PUBLISHED)
                    .createdAt(base.plusSeconds(i * 60L)).updatedAt(base.plusSeconds(i * 60L)).build()));
        }
        // Under newest (DESC): [4, 3] page 0, [2, 1] page 1, [0] page 2
        CommentDocument oldestRoot = blogRoots.get(0);
        CommentDocument replyOnOldest = commentRepository.save(CommentDocument.builder()
                .targetType(CommentTargetType.BLOG_POST).targetId(postA.getId())
                .authorId("u-replier").authorType(CommentAuthorType.USER)
                .parentId(oldestRoot.getId()).rootId(oldestRoot.getId())
                .content("Reply to oldest").status(CommentStatus.PUBLISHED)
                .createdAt(base.plusSeconds(600)).updatedAt(base.plusSeconds(600)).build());

        // Focus on reply under oldest root (page 2 in newest order, even when caller passed page=0)
        mockMvc.perform(get("/api/blog/posts/{postId}/comments", postA.getSlug())
                        .param("page", "0").param("pageSize", "2").param("sortBy", "newest")
                        .param("focusId", replyOnOldest.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(2))
                .andExpect(jsonPath("$.items[0].id").value(oldestRoot.getId()))
                .andExpect(jsonPath("$.items[0].replies[0].id").value(replyOnOldest.getId()));

        // Under sortBy=oldest (ASC): [0, 1] page 0, [2, 3] page 1, [4] page 2
        mockMvc.perform(get("/api/blog/posts/{postId}/comments", postA.getId())
                        .param("page", "0").param("pageSize", "2").param("sortBy", "oldest")
                        .param("focusId", blogRoots.get(4).getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(2))
                .andExpect(jsonPath("$.items[0].id").value(blogRoots.get(4).getId()));

        // Wrong post -> 404 INTERACTION_TARGET_NOT_FOUND
        CommentDocument postBComment = commentRepository.save(CommentDocument.builder()
                .targetType(CommentTargetType.BLOG_POST).targetId(postB.getId())
                .authorId("u-b").authorType(CommentAuthorType.USER)
                .content("Other post").status(CommentStatus.PUBLISHED)
                .createdAt(base).updatedAt(base).build());
        mockMvc.perform(get("/api/blog/posts/{postId}/comments", postA.getId())
                        .param("focusId", postBComment.getId()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("INTERACTION_TARGET_NOT_FOUND"));

        // Hidden reply -> 404; published reply under hidden root -> 404
        CommentDocument hiddenRoot = commentRepository.save(CommentDocument.builder()
                .targetType(CommentTargetType.BLOG_POST).targetId(postA.getId())
                .authorId("u-h").authorType(CommentAuthorType.USER)
                .content("Hidden root").status(CommentStatus.HIDDEN)
                .createdAt(base).updatedAt(base).build());
        CommentDocument pubReplyUnderHidden = commentRepository.save(CommentDocument.builder()
                .targetType(CommentTargetType.BLOG_POST).targetId(postA.getId())
                .authorId("u-r").authorType(CommentAuthorType.USER)
                .parentId(hiddenRoot.getId()).rootId(hiddenRoot.getId())
                .content("Orphan published reply").status(CommentStatus.PUBLISHED)
                .createdAt(base.plusSeconds(10)).updatedAt(base.plusSeconds(10)).build());
        mockMvc.perform(get("/api/blog/posts/{postId}/comments", postA.getId())
                        .param("focusId", pubReplyUnderHidden.getId()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("INTERACTION_TARGET_NOT_FOUND"));

        // Event Q&A (public + organizer)
        List<CommentDocument> qRoots = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            qRoots.add(commentRepository.save(CommentDocument.builder()
                    .targetType(CommentTargetType.EVENT).targetId(eventA.getId())
                    .authorId("u-q" + i).authorType(CommentAuthorType.USER)
                    .content("Parking question " + i).status(CommentStatus.PUBLISHED)
                    .createdAt(base.plusSeconds(i * 60L)).updatedAt(base.plusSeconds(i * 60L)).build()));
        }
        CommentDocument q0 = qRoots.get(0); // newest -> [3,2] p0, [1,0] p1
        CommentDocument qReply = commentRepository.save(CommentDocument.builder()
                .targetType(CommentTargetType.EVENT).targetId(eventA.getId())
                .organizerId(orgA.getId()).authorId("u-ownerA").authorType(CommentAuthorType.ORGANIZER)
                .parentId(q0.getId()).rootId(q0.getId())
                .content("Free parking").status(CommentStatus.PUBLISHED)
                .createdAt(base.plusSeconds(900)).updatedAt(base.plusSeconds(900)).build());

        mockMvc.perform(get("/api/events/{eventId}/questions", eventA.getId())
                        .param("page", "0").param("pageSize", "2").param("focusId", qReply.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.items[*].id", hasItem(q0.getId())));

        // Keyword filter mismatch -> 404
        mockMvc.perform(get("/api/events/{eventId}/questions", eventA.getId())
                        .param("keyword", "nonexistent").param("focusId", q0.getId()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("INTERACTION_TARGET_NOT_FOUND"));

        // Organizer Q&A: revoked access returns 403 even with valid focusId; valid access resolves page 1
        mockMvc.perform(get("/api/organizer/events/{eventId}/questions", eventA.getId())
                        .with(authentication(auth("u-revoked", "USER")))
                        .header("Authorization", "kc-u-revoked")
                        .param("focusId", q0.getId()))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/organizer/events/{eventId}/questions", eventA.getId())
                        .with(authentication(auth("u-ownerA", "USER")))
                        .header("Authorization", "kc-u-ownerA")
                        .param("pageSize", "2").param("focusId", qReply.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.items[*].id", hasItem(q0.getId())));
    }

    @Test
    void publicMyAndOrganizerReviewsResolveFocusIdBypassCacheAndEnforceScopeAndFilters() throws Exception {
        Instant base = Instant.parse("2026-11-02T10:00:00Z");
        List<ReviewDocument> eventAReviews = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            eventAReviews.add(reviewRepository.save(ReviewDocument.builder()
                    .userId("u-cust-" + i).eventId(eventA.getId()).organizerId(orgA.getId())
                    .rating(5 - (i % 2)).content("Review " + i)
                    .status(ReviewStatus.PUBLISHED)
                    .helpfulCount(i == 0 ? 10L : i) // r0 has highest helpfulCount!
                    .replyCount(0).createdAt(base.plusSeconds(i * 60L)).updatedAt(base.plusSeconds(i * 60L)).build()));
        }
        // r0: oldest createdAt (page 2 in newest sort), highest helpfulCount (page 0 in helpful sort)
        ReviewDocument r0 = eventAReviews.get(0);
        ReviewReplyDocument r0Reply = replyRepository.save(ReviewReplyDocument.builder()
                .reviewId(r0.getId()).organizerId(orgA.getId()).authorId("u-ownerA")
                .content("Thanks!").status(ReplyStatus.PUBLISHED)
                .createdAt(base.plusSeconds(500)).updatedAt(base.plusSeconds(500)).build());
        r0.setReplyCount(1);
        reviewRepository.save(r0);

        // Prime Redis cache with page=0 anonymous response first!
        mockMvc.perform(get("/api/events/{eventId}/reviews", eventA.getId())
                        .param("page", "0").param("pageSize", "2").param("sortBy", "newest"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(0));

        // Now focusId on r0Reply (anonymous!) MUST bypass Redis cache and return page 2
        mockMvc.perform(get("/api/events/{eventId}/reviews", eventA.getId())
                        .param("page", "0").param("pageSize", "2").param("sortBy", "newest")
                        .param("focusId", r0Reply.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(2))
                .andExpect(jsonPath("$.items[0].id").value(r0.getId()));

        // Under sortBy=helpful: [i0(10), i4(4)] p0, [i3(3), i2(2)] p1, [i1(1)] p2
        mockMvc.perform(get("/api/events/{eventId}/reviews", eventA.getId())
                        .param("page", "0").param("pageSize", "2").param("sortBy", "helpful")
                        .param("focusId", eventAReviews.get(3).getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.items[*].id", hasItem(eventAReviews.get(3).getId())));

        mockMvc.perform(get("/api/events/{eventId}/reviews", eventA.getId())
                        .param("page", "0").param("pageSize", "2").param("sortBy", "helpful")
                        .param("focusId", eventAReviews.get(1).getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(2))
                .andExpect(jsonPath("$.items[0].id").value(eventAReviews.get(1).getId()));

        // Rating filter mismatch -> 404 INTERACTION_TARGET_NOT_FOUND
        mockMvc.perform(get("/api/events/{eventId}/reviews", eventA.getId())
                        .param("rating", "1").param("focusId", r0.getId()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("INTERACTION_TARGET_NOT_FOUND"));

        // Customer /me/reviews: create 4 reviews for u-me across events -> oldest on page 1
        List<ReviewDocument> myRevs = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            myRevs.add(reviewRepository.save(ReviewDocument.builder()
                    .userId("u-me").eventId("ev-" + i).organizerId(orgA.getId())
                    .rating(4).content("My rev " + i)
                    .status(i == 0 ? ReviewStatus.HIDDEN : ReviewStatus.PUBLISHED)
                    .createdAt(base.plusSeconds(i * 60L)).updatedAt(base.plusSeconds(i * 60L)).build()));
        }
        mockMvc.perform(get("/api/me/reviews")
                        .with(authentication(auth("u-me", "USER")))
                        .header("Authorization", "kc-u-me")
                        .param("page", "0").param("pageSize", "2").param("focusId", myRevs.get(0).getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.items[*].id", hasItem(myRevs.get(0).getId())));

        // Foreign review on /me/reviews -> 404
        mockMvc.perform(get("/api/me/reviews")
                        .with(authentication(auth("u-me", "USER")))
                        .header("Authorization", "kc-u-me")
                        .param("focusId", r0.getId()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("INTERACTION_TARGET_NOT_FOUND"));

        // Organizer scoped & event reviews: revoked user gets 403 on event reviews, 404 on scoped reviews
        mockMvc.perform(get("/api/organizer/events/{eventId}/reviews", eventA.getId())
                        .with(authentication(auth("u-revoked", "USER")))
                        .header("Authorization", "kc-u-revoked")
                        .param("focusId", r0.getId()))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/organizer/reviews")
                        .with(authentication(auth("u-ownerA", "USER")))
                        .header("Authorization", "kc-u-ownerA")
                        .param("eventId", eventA.getId())
                        .param("page", "0").param("pageSize", "2")
                        .param("focusId", r0Reply.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(2))
                .andExpect(jsonPath("$.items[0].id").value(r0.getId()));

        mockMvc.perform(get("/api/organizer/events/{eventId}/reviews", eventA.getId())
                        .with(authentication(auth("u-ownerA", "USER")))
                        .header("Authorization", "kc-u-ownerA")
                        .param("page", "0").param("pageSize", "2")
                        .param("focusId", r0Reply.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(2))
                .andExpect(jsonPath("$.items[0].id").value(r0.getId()));

        // Event mismatch on organizer event reviews -> 404
        mockMvc.perform(get("/api/organizer/events/{eventId}/reviews", eventB.getId())
                        .with(authentication(auth("u-ownerA", "USER")))
                        .header("Authorization", "kc-u-ownerA")
                        .param("focusId", r0.getId()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("INTERACTION_TARGET_NOT_FOUND"));
    }

    private BlogPost savePublishedPost(String slug) {
        BlogPost post = new BlogPost();
        post.setSlug(slug);
        post.setAuthorId("u-ownerA");
        post.setAuthorType(AuthorType.ORGANIZER);
        post.setOrganizerId("u-ownerA");
        post.setOrganizerProfileId(orgA.getId());
        post.setStatus(PostStatus.PUBLISHED);
        post = blogPosts.save(post);
        BlogRevision rev = new BlogRevision();
        rev.setPostId(post.getId());
        rev.setVersionNumber(1);
        rev.setTitle("Title " + slug);
        rev.setContentJson("{\"type\":\"doc\",\"content\":[]}");
        rev.setCreatedBy("u-ownerA");
        rev.setStatus(RevisionStatus.APPROVED);
        rev = blogRevisions.save(rev);
        post.setPublishedRevisionId(rev.getId());
        return blogPosts.save(post);
    }

    private Authentication auth(String userId, String role) {
        String r = "ADMIN".equals(role) ? "ROLE_ADMIN" : "ROLE_USER";
        Jwt jwt = Jwt.withTokenValue("kc-" + userId).header("alg", "none").subject(userId).claim("roles", List.of(r)).build();
        return converter.convert(jwt);
    }
}
