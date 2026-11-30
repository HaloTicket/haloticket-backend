package com.haloticket.event_service.interaction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.event_service.blog.entity.BlogNotificationOutbox;
import com.haloticket.event_service.blog.entity.BlogPost;
import com.haloticket.event_service.blog.entity.BlogRevision;
import com.haloticket.event_service.blog.entity.BlogRevisionLinks.RevisionEvent;
import com.haloticket.event_service.blog.model.BlogModel.AuthorType;
import com.haloticket.event_service.blog.model.BlogModel.PostStatus;
import com.haloticket.event_service.blog.model.BlogModel.RevisionStatus;
import com.haloticket.event_service.blog.repository.BlogNotificationOutboxRepository;
import com.haloticket.event_service.blog.repository.BlogPostRepository;
import com.haloticket.event_service.blog.repository.BlogRevisionEventRepository;
import com.haloticket.event_service.blog.repository.BlogRevisionRepository;
import com.haloticket.event_service.blog.service.BlogDomainEvent;
import com.haloticket.event_service.blog.service.BlogNotificationOutboxService;
import com.haloticket.event_service.bootstrap.DataInitializer;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.entity.EventShowtime;
import com.haloticket.event_service.event.model.EventOrganizerStatus;
import com.haloticket.event_service.event.model.EventStatus;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.interaction.config.InteractionMongoIndexInitializer;
import com.haloticket.event_service.interaction.document.*;
import com.haloticket.event_service.interaction.dto.InteractionDtos.*;
import com.haloticket.event_service.interaction.model.InteractionModel.*;
import com.haloticket.event_service.interaction.repository.*;
import com.haloticket.event_service.interaction.service.*;
import com.haloticket.event_service.member.entity.StaffAssignment;
import com.haloticket.event_service.member.model.StaffAssignmentStatus;
import com.haloticket.event_service.member.model.StaffRole;
import com.haloticket.event_service.member.repository.StaffAssignmentRepository;
import com.haloticket.event_service.organizer.entity.OrganizerFollow;
import com.haloticket.event_service.organizer.entity.OrganizerMember;
import com.haloticket.event_service.organizer.model.OrganizerMemberRole;
import com.haloticket.event_service.organizer.model.OrganizerMembershipStatus;
import com.haloticket.event_service.organizer.repository.OrganizerMemberRepository;
import com.haloticket.event_service.organizer.service.OrganizerFollowerNotifications;
import com.haloticket.event_service.shared.authz.CallerIds;
import com.haloticket.event_service.shared.client.InternalUserResponse;
import com.haloticket.event_service.shared.client.NotificationAdminDirectoryClient;
import com.haloticket.event_service.shared.client.OrganizerEligibilityResponse;
import com.haloticket.event_service.shared.client.TicketAttendanceClient;
import com.haloticket.event_service.shared.client.TicketAttendanceClient.AttendanceVerificationResponse;
import com.haloticket.event_service.shared.client.TicketAttendanceClient.CheckedInTicketRecord;
import com.haloticket.event_service.shared.client.TicketAttendanceClient.EventAttendeeRecord;
import com.haloticket.event_service.shared.client.UserInternalServiceClient;
import com.haloticket.event_service.shared.client.UserServiceClient;
import com.haloticket.event_service.shared.config.DatabaseSchemaInitializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "INTERACTION_TEST_MONGODB_URI", matches = ".+")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:interactionproducers;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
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
class InteractionProducersAndTxIntegrationTest {

    private static final String TEST_MONGO_DB = "haloticket_int_prod_test_" + UUID.randomUUID().toString().replace("-", "");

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

    @Autowired MongoTemplate mongoTemplate;
    @Autowired CallerIds callerIds;
    @Autowired EventOrganizerRepository organizers;
    @Autowired OrganizerMemberRepository organizerMembers;
    @Autowired EventRepository events;
    @Autowired StaffAssignmentRepository assignments;
    @Autowired BlogPostRepository blogPosts;
    @Autowired BlogRevisionRepository blogRevisions;
    @Autowired BlogRevisionEventRepository blogRevisionEvents;
    @Autowired BlogNotificationOutboxRepository blogOutboxRepository;
    @Autowired BlogNotificationOutboxService blogNotificationOutboxService;

    @Autowired ReviewRepository reviewRepository;
    @Autowired ReviewReplyRepository replyRepository;
    @Autowired CommentRepository commentRepository;
    @Autowired ModerationLogRepository moderationLogRepository;
    @MockitoSpyBean InteractionNotificationOutboxRepository outboxRepository;

    @Autowired CommentService commentService;
    @Autowired ReviewService reviewService;
    @Autowired OrganizerReviewService organizerReviewService;
    @Autowired ReportAndModerationService reportAndModerationService;
    @Autowired InteractionNotificationOutboxPublisher outboxPublisher;
    @Autowired ReviewInvitationScheduler reviewInvitationScheduler;
    @Autowired OrganizerFollowerNotifications followerNotifications;

    @MockitoBean DataInitializer dataInitializer;
    @MockitoBean DatabaseSchemaInitializer schemaInitializer;
    @MockitoBean UserServiceClient users;
    @MockitoBean UserInternalServiceClient userInternalClient;
    @MockitoBean NotificationAdminDirectoryClient adminDirectoryClient;
    @MockitoBean TicketAttendanceClient ticketAttendanceClient;
    @MockitoBean KafkaTemplate<String, Object> kafkaTemplate;

    private static MongoTemplate staticMongo;

    private EventOrganizer orgA;
    private EventOrganizer orgB;
    private Event eventA;
    private Event eventPrivate;

    @BeforeEach
    void setUp() {
        staticMongo = mongoTemplate;
        for (String col : List.of("reviews", "review_replies", "comments", "rating_summaries",
                "interaction_reports", "interaction_reactions", "moderation_logs", "review_revisions",
                "interaction_media", "interaction_notification_outbox", "organizer_follows")) {
            mongoTemplate.dropCollection(col);
        }
        InteractionMongoIndexInitializer.ensureIndexes(mongoTemplate);
        reviewInvitationScheduler.resetCursor();

        reset(outboxRepository);
        blogOutboxRepository.deleteAll();
        blogRevisionEvents.deleteAll();
        blogRevisions.deleteAll();
        blogPosts.deleteAll();
        assignments.deleteAll();
        events.deleteAll();
        organizerMembers.deleteAll();
        organizers.deleteAll();
        callerIds.clear();

        when(userInternalClient.getUserById(anyString())).thenAnswer(inv -> {
            String id = inv.getArgument(0);
            return InternalUserResponse.builder().id(id).fullName("Name " + id).email(id + "@example.com").status("ACTIVE").build();
        });
        when(users.getOrganizerEligibility(anyString())).thenAnswer(inv ->
                new OrganizerEligibilityResponse(true, inv.getArgument(0), null, null));
        when(kafkaTemplate.send(anyString(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));

        orgA = organizers.save(EventOrganizer.builder()
                .userId("u-ownerA").name("Org A").slug("org-a-" + UUID.randomUUID().toString().substring(0, 6))
                .status(EventOrganizerStatus.ACTIVE).build());
        organizerMembers.save(OrganizerMember.builder()
                .organizerId(orgA.getId()).userId("u-ownerA")
                .role(OrganizerMemberRole.OWNER).membershipStatus(OrganizerMembershipStatus.ACTIVE).build());
        organizerMembers.save(OrganizerMember.builder()
                .organizerId(orgA.getId()).userId("u-mgrA")
                .role(OrganizerMemberRole.MANAGER).membershipStatus(OrganizerMembershipStatus.ACTIVE).build());
        organizerMembers.save(OrganizerMember.builder()
                .organizerId(orgA.getId()).userId("u-staffRoA")
                .role(OrganizerMemberRole.STAFF).membershipStatus(OrganizerMembershipStatus.ACTIVE).build());
        organizerMembers.save(OrganizerMember.builder()
                .organizerId(orgA.getId()).userId("u-revokedOrgA")
                .role(OrganizerMemberRole.ADMIN).membershipStatus(OrganizerMembershipStatus.REVOKED).build());

        orgB = organizers.save(EventOrganizer.builder()
                .userId("u-ownerB").name("Org B").slug("org-b-" + UUID.randomUUID().toString().substring(0, 6))
                .status(EventOrganizerStatus.ACTIVE).build());
        organizerMembers.save(OrganizerMember.builder()
                .organizerId(orgB.getId()).userId("u-ownerB")
                .role(OrganizerMemberRole.OWNER).membershipStatus(OrganizerMembershipStatus.ACTIVE).build());

        eventA = events.save(Event.builder()
                .title("Public Event A")
                .primaryOrganizerId(orgA.getId())
                .organizers(new ArrayList<>(List.of(orgA)))
                .createdBy("u-ownerA")
                .eventStatus(EventStatus.LIVE)
                .isPrivate(false)
                .startTime(LocalDateTime.now().minusDays(2))
                .endTime(LocalDateTime.now().minusDays(1))
                .build());
        assignments.save(StaffAssignment.builder()
                .event(eventA).userId("u-evAdminA").role(StaffRole.ADMIN).status(StaffAssignmentStatus.ACTIVE).build());
        assignments.save(StaffAssignment.builder()
                .event(eventA).userId("u-checkinA").role(StaffRole.CHECKIN_STAFF).status(StaffAssignmentStatus.ACTIVE).build());
        assignments.save(StaffAssignment.builder()
                .event(eventA).userId("u-revokedEvA").role(StaffRole.MANAGER).status(StaffAssignmentStatus.REVOKED).build());

        eventPrivate = events.save(Event.builder()
                .title("Secret Private Event")
                .primaryOrganizerId(orgA.getId())
                .organizers(new ArrayList<>(List.of(orgA)))
                .createdBy("u-ownerA")
                .eventStatus(EventStatus.LIVE)
                .isPrivate(true)
                .startTime(LocalDateTime.now().minusDays(2))
                .endTime(LocalDateTime.now().minusDays(1))
                .build());
    }

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    @AfterAll
    static void dropDb() {
        if (staticMongo != null) {
            staticMongo.getDb().drop();
        }
    }

    @Test
    void permissionAwareRecipientsLegacyFallbackAndCrossOrgIsolation() throws Exception {
        // Legacy event without OrganizerMember rows: createdBy notified unless revoked
        Event legacyEvent = events.save(Event.builder()
                .title("Legacy Event").createdBy("u-legacyCreator")
                .eventStatus(EventStatus.LIVE).isPrivate(false)
                .startTime(LocalDateTime.now().minusDays(2)).endTime(LocalDateTime.now().minusDays(1)).build());
        Event legacyRevokedEvent = events.save(Event.builder()
                .title("Legacy Revoked").createdBy("u-revokedCreator")
                .eventStatus(EventStatus.LIVE).isPrivate(false)
                .startTime(LocalDateTime.now().minusDays(2)).endTime(LocalDateTime.now().minusDays(1)).build());
        assignments.save(StaffAssignment.builder()
                .event(legacyRevokedEvent).userId("u-revokedCreator").role(StaffRole.OWNER).status(StaffAssignmentStatus.REVOKED).build());

        mockCheckedIn(eventA.getId(), "u-cust1", "t-1");
        reviewService.createReview(eventA.getId(), "u-cust1", new CreateReviewRequest(5, "Great!", List.of()));

        List<InteractionNotificationOutboxDocument> reviewMsgs = outboxByType("REVIEW_CREATED");
        assertThat(recipientsOf(reviewMsgs))
                .containsExactlyInAnyOrder("u-ownerA", "u-mgrA", "u-evAdminA");
        // Never leaks to STAFF, CHECKIN_STAFF, REVOKED, or Org B
        assertThat(recipientsOf(reviewMsgs))
                .doesNotContain("u-staffRoA", "u-checkinA", "u-revokedOrgA", "u-revokedEvA", "u-ownerB");
        for (InteractionNotificationOutboxDocument doc : reviewMsgs) {
            JsonNode payload = json.readTree(doc.getPayload());
            assertThat(payload.path("notificationEventId").asText()).contains(":v1:");
            assertThat(payload.path("occurredAt").asText()).isNotBlank();
            assertThat(payload.path("organizerId").asText()).isEqualTo(orgA.getId());
            assertThat(payload.path("organizerName").asText()).isEqualTo("Org A");
            assertThat(payload.path("actorId").asText()).isEqualTo("u-cust1");
            assertThat(payload.path("actorName").asText()).isEqualTo("Name u-cust1");
        }

        // Legacy creator receives notification; revoked creator does not
        commentService.createComment("u-cust1", new CreateCommentRequest("EVENT", legacyEvent.getId(), null, "Question?"));
        commentService.createComment("u-cust1", new CreateCommentRequest("EVENT", legacyRevokedEvent.getId(), null, "Question 2?"));
        List<InteractionNotificationOutboxDocument> qMsgs = outboxByType("EVENT_QUESTION_CREATED");
        assertThat(recipientsOf(qMsgs)).containsExactly("u-legacyCreator");
    }

    @Test
    void blogCommentsRepliesLikesEventQnAReviewsHelpfulAndSuppressionsWorkEndToEnd() throws Exception {
        // Blog post with distinct owner/author/orgProfile/linkedEvent
        BlogPost post = new BlogPost();
        post.setSlug("blog-producer-test");
        post.setAuthorId("u-blogAuthor");
        post.setAuthorType(AuthorType.ORGANIZER);
        post.setOrganizerId("u-ownerA");
        post.setOrganizerProfileId(orgA.getId());
        post.setStatus(PostStatus.PUBLISHED);
        post = blogPosts.save(post);

        BlogRevision rev = new BlogRevision();
        rev.setPostId(post.getId());
        rev.setVersionNumber(1);
        rev.setTitle("Blog Producer Title");
        rev.setContentJson("{\"type\":\"doc\",\"content\":[]}");
        rev.setCreatedBy("u-blogAuthor");
        rev.setStatus(RevisionStatus.APPROVED);
        rev = blogRevisions.save(rev);
        post.setPublishedRevisionId(rev.getId());
        post = blogPosts.save(post);
        blogRevisionEvents.save(new RevisionEvent(rev.getId(), eventA.getId(), 0));

        // 1. Top-level blog comment -> BLOG_COMMENT_CREATED to owner, author, OWNER/ADMIN/MANAGER of orgA, BLOG_MANAGE on eventA
        CommentItem rootBlogComment = commentService.createComment(
                "u-reader1", new CreateCommentRequest("BLOG_POST", post.getId(), null, "Nice post!"));
        List<InteractionNotificationOutboxDocument> blogCreated = outboxByType("BLOG_COMMENT_CREATED");
        assertThat(recipientsOf(blogCreated))
                .containsExactlyInAnyOrder("u-ownerA", "u-blogAuthor", "u-mgrA", "u-evAdminA");
        assertThat(recipientsOf(blogCreated)).doesNotContain("u-staffRoA", "u-checkinA", "u-revokedOrgA", "u-reader1");

        // 2. Child reply & reply-to-child reply -> replyToCommentId/replyToUserId populated while parentId = rootId
        CommentItem childReply = commentService.createComment(
                "u-reader2", new CreateCommentRequest("BLOG_POST", post.getId(), rootBlogComment.id(), "Agreed!"));
        CommentItem nestedReply = commentService.createComment(
                "u-reader3", new CreateCommentRequest("BLOG_POST", post.getId(), childReply.id(), "Me too!"));
        CommentDocument nestedDoc = commentRepository.findById(nestedReply.id()).orElseThrow();
        assertThat(nestedDoc.getParentId()).isEqualTo(rootBlogComment.id());
        assertThat(nestedDoc.getRootId()).isEqualTo(rootBlogComment.id());
        assertThat(nestedDoc.getReplyToCommentId()).isEqualTo(childReply.id());
        assertThat(nestedDoc.getReplyToUserId()).isEqualTo("u-reader2");

        List<InteractionNotificationOutboxDocument> blogRepliedForNested = outboxRepository.findAll().stream()
                .filter(o -> "BLOG_COMMENT_REPLIED".equals(o.getEventType()) && o.getEventKey().contains(nestedReply.id()))
                .toList();
        assertThat(recipientsOf(blogRepliedForNested)).containsExactlyInAnyOrder("u-reader2", "u-reader1");

        // 3. Blog comment like: first like notifies, duplicate/self/unlike do NOT
        commentService.setBlogCommentLike(childReply.id(), "u-reader3", true);
        commentService.setBlogCommentLike(childReply.id(), "u-reader3", true); // duplicate
        commentService.setBlogCommentLike(childReply.id(), "u-reader2", true); // self
        commentService.setBlogCommentLike(childReply.id(), "u-reader3", false); // unlike
        List<InteractionNotificationOutboxDocument> likes = outboxByType("BLOG_COMMENT_LIKED");
        assertThat(likes).hasSize(1);
        JsonNode likePayload = json.readTree(likes.get(0).getPayload());
        assertThat(likePayload.path("recipientUserId").asText()).isEqualTo("u-reader2");
        assertThat(likePayload.path("parentCommentId").asText()).isEqualTo(rootBlogComment.id());
        assertThat(likePayload.path("postSlug").asText()).isEqualTo("blog-producer-test");

        // 4. Event Q&A customer reply (official="false") and organizer reply (official="true")
        CommentItem qRoot = commentService.createComment(
                "u-asker", new CreateCommentRequest("EVENT", eventA.getId(), null, "Parking available?"));
        CommentItem qOrgReply = organizerReviewService != null
                ? commentService.replyToQuestionAsOrganizer(qRoot.id(), "u-mgrA", "Yes, free parking!")
                : null;
        assertThat(qOrgReply).isNotNull();
        CommentItem qCustomerFollowup = commentService.createComment(
                "u-asker2", new CreateCommentRequest("EVENT", eventA.getId(), qOrgReply.id(), "Thanks for confirming!"));

        List<InteractionNotificationOutboxDocument> qReplies = outboxByType("EVENT_QUESTION_REPLIED");
        List<InteractionNotificationOutboxDocument> officialReplies = qReplies.stream()
                .filter(o -> o.getEventKey().equals("EVENT_QUESTION_REPLIED:" + qOrgReply.id())).toList();
        assertThat(officialReplies).hasSize(1);
        assertThat(json.readTree(officialReplies.get(0).getPayload()).path("official").asText()).isEqualTo("true");
        assertThat(json.readTree(officialReplies.get(0).getPayload()).path("organizerName").asText()).isEqualTo("Org A");

        List<InteractionNotificationOutboxDocument> customerReplies = qReplies.stream()
                .filter(o -> o.getEventKey().startsWith("EVENT_QUESTION_REPLIED:" + qCustomerFollowup.id())).toList();
        assertThat(recipientsOf(customerReplies)).containsExactlyInAnyOrder("u-ownerA", "u-mgrA", "u-evAdminA", "u-asker");
        assertThat(json.readTree(customerReplies.get(0).getPayload()).path("official").asText()).isEqualTo("false");

        // 5. Review helpful, delete & recreate (versioned key :v2), and delete suppressions
        mockCheckedIn(eventA.getId(), "u-reviewer1", "t-r1");
        MyReviewItem rev1 = reviewService.createReview(eventA.getId(), "u-reviewer1", new CreateReviewRequest(5, "Solid", List.of()));
        reviewService.toggleHelpful(rev1.id(), "u-reader1", true);
        reviewService.toggleHelpful(rev1.id(), "u-reader1", true); // dup
        reviewService.toggleHelpful(rev1.id(), "u-reviewer1", true); // self
        reviewService.toggleHelpful(rev1.id(), "u-reader1", false); // unhelpful
        assertThat(outboxByType("REVIEW_HELPFUL")).hasSize(1);

        // Delete review, reply, comment -> ZERO notifications emitted
        ReviewReplyDto revReply = organizerReviewService.createReply(rev1.id(), "u-mgrA", "Thank you!");
        assertThat(revReply).isNotNull();
        long countBeforeDeletes = outboxRepository.count();
        organizerReviewService.deleteReply(rev1.id(), "u-ownerA");
        reviewService.deleteReview(rev1.id(), "u-reviewer1");
        commentService.deleteComment(nestedReply.id(), "u-reader3");
        assertThat(outboxRepository.count()).isEqualTo(countBeforeDeletes);

        // Recreate review -> versioned key :v2 emits fresh REVIEW_CREATED
        reviewService.createReview(eventA.getId(), "u-reviewer1", new CreateReviewRequest(4, "Re-reviewed", List.of()));
        assertThat(outboxByType("REVIEW_CREATED").stream().anyMatch(o -> o.getEventKey().contains(":v2:"))).isTrue();
    }

    @Test
    void moderationReportsPrivacyDeterministicKeysAndFollowerExclusionsWork() throws Exception {
        // Private event report MUST NOT disclose eventId in ADMIN payload
        mockCheckedIn(eventPrivate.getId(), "u-privUser", "t-priv");
        MyReviewItem privReview = reviewService.createReview(eventPrivate.getId(), "u-privUser", new CreateReviewRequest(2, "Bad", List.of()));
        ReportItem privReport = reportAndModerationService.createReport("u-rep1",
                new CreateReportRequest("REVIEW", privReview.id(), "SPAM", "Spam"));
        InteractionNotificationOutboxDocument privReportOutbox = outboxByType("INTERACTION_REPORT_CREATED").stream()
                .filter(o -> o.getEventKey().equals("INTERACTION_REPORT_CREATED:" + privReport.id())).findFirst().orElseThrow();
        JsonNode privPayload = json.readTree(privReportOutbox.getPayload());
        assertThat(privPayload.path("recipientUserId").asText()).isEqualTo("ADMIN");
        assertThat(privPayload.has("eventId")).isFalse();

        // Public review + reply moderation + report resolution (admin self-report skipped)
        mockCheckedIn(eventA.getId(), "u-pubUser", "t-pub");
        MyReviewItem pubReview = reviewService.createReview(eventA.getId(), "u-pubUser", new CreateReviewRequest(4, "Good", List.of()));
        ReviewReplyDto pubReply = organizerReviewService.createReply(pubReview.id(), "u-mgrA", "Thanks");

        ReportItem adminSelfRep = reportAndModerationService.createReport("u-admin1",
                new CreateReportRequest("REVIEW_REPLY", pubReply.id(), "OTHER", "Check"));
        ReportItem userRep = reportAndModerationService.createReport("u-rep2",
                new CreateReportRequest("REVIEW_REPLY", pubReply.id(), "SPAM", "Spam reply"));

        asAdmin("u-admin1");
        // Resolve with HIDE_CONTENT -> hides reply, sets review.replyCount=0, notifies REVIEW_REPLY_HIDDEN & REPORT_RESOLVED (skipping u-admin1)
        reportAndModerationService.resolveReport(userRep.id(), "u-admin1",
                new ResolveReportRequest("HIDE_CONTENT", "Confirmed reply spam", true));
        assertThat(reviewRepository.findById(pubReview.id()).orElseThrow().getReplyCount()).isZero();

        // Idempotent hide on already-HIDDEN reply -> NO duplicate REVIEW_REPLY_HIDDEN
        int hiddenReplyNotifCount = outboxByType("REVIEW_REPLY_HIDDEN").size();
        reportAndModerationService.hideInteraction("REVIEW_REPLY", pubReply.id(), "u-admin1", "Hide again");
        assertThat(outboxByType("REVIEW_REPLY_HIDDEN")).hasSize(hiddenReplyNotifCount);

        // Restore reply -> replyCount=1 and REVIEW_REPLY_RESTORED
        reportAndModerationService.restoreInteraction("REVIEW_REPLY", pubReply.id(), "u-admin1", "Restored");
        assertThat(reviewRepository.findById(pubReview.id()).orElseThrow().getReplyCount()).isEqualTo(1L);
        assertThat(recipientsOf(outboxByType("REVIEW_REPLY_RESTORED")))
                .containsExactlyInAnyOrder("u-ownerA", "u-mgrA", "u-evAdminA");

        // REPORT_RESOLVED must notify u-rep2, skip u-admin1
        List<InteractionNotificationOutboxDocument> resolved = outboxByType("REPORT_RESOLVED");
        assertThat(recipientsOf(resolved)).containsExactly("u-rep2");
        assertThat(recipientsOf(resolved)).doesNotContain("u-admin1");
        assertThat(adminSelfRep.id()).isNotBlank();

        // Comment hide/restore updates parent replyCount and emits deterministic key
        CommentItem qRoot = commentService.createComment("u-asker", new CreateCommentRequest("EVENT", eventA.getId(), null, "Root Q"));
        CommentItem qChild = commentService.createComment("u-asker2", new CreateCommentRequest("EVENT", eventA.getId(), qRoot.id(), "Child Q"));
        reportAndModerationService.hideInteraction("COMMENT", qChild.id(), "u-admin1", "Off topic");
        assertThat(commentRepository.findById(qRoot.id()).orElseThrow().getReplyCount()).isZero();
        reportAndModerationService.restoreInteraction("COMMENT", qChild.id(), "u-admin1", "Allowed");
        assertThat(commentRepository.findById(qRoot.id()).orElseThrow().getReplyCount()).isEqualTo(1L);
        assertThat(outboxByType("COMMENT_HIDDEN")).hasSize(1);
        assertThat(outboxByType("COMMENT_RESTORED")).hasSize(1);

        // Follower notification excludes post author, organizerId, and active members of profile
        BlogPost followPost = new BlogPost();
        followPost.setSlug("follow-exclude-test");
        followPost.setAuthorId("u-extAuthor");
        followPost.setAuthorType(AuthorType.ORGANIZER);
        followPost.setOrganizerId("u-ownerA");
        followPost.setOrganizerProfileId(orgA.getId());
        followPost.setStatus(PostStatus.PUBLISHED);
        followPost.setPublishedAt(LocalDateTime.now().minusMinutes(5));
        followPost = blogPosts.save(followPost);
        BlogRevision followRev = new BlogRevision();
        followRev.setPostId(followPost.getId());
        followRev.setVersionNumber(1);
        followRev.setTitle("Follow Post");
        followRev.setContentJson("{\"type\":\"doc\",\"content\":[]}");
        followRev.setCreatedBy("u-extAuthor");
        followRev.setStatus(RevisionStatus.APPROVED);
        followRev = blogRevisions.save(followRev);
        followPost.setPublishedRevisionId(followRev.getId());
        blogPosts.save(followPost);

        for (String followerId : List.of("u-extAuthor", "u-ownerA", "u-mgrA", "u-extFollower")) {
            mongoTemplate.save(new OrganizerFollow(orgA.getId().length() + ":" + orgA.getId() + followerId,
                    orgA.getId(), followerId, Instant.now().minusSeconds(3600)));
        }
        followerNotifications.queueUpdates();
        assertThat(recipientsOf(outboxByType("FOLLOWED_POST_PUBLISHED"))).containsExactly("u-extFollower");
    }

    @Test
    void atomicMongoRollbackOnOutboxFailureAndOutboxLeaseRetryBackoff() {
        // 1. Atomic rollback: simulate outbox write failure -> review & revision & comment MUST roll back
        mockCheckedIn(eventA.getId(), "u-txUser", "t-tx");
        doThrow(new RuntimeException("Simulated Mongo outbox failure")).when(outboxRepository).save(any());

        assertThatThrownBy(() -> reviewService.createReview(
                eventA.getId(), "u-txUser", new CreateReviewRequest(5, "Should roll back", List.of())))
                .isInstanceOf(RuntimeException.class);
        assertThat(reviewRepository.findByUserIdAndEventId("u-txUser", eventA.getId())).isEmpty();

        assertThatThrownBy(() -> commentService.createComment(
                "u-txUser", new CreateCommentRequest("EVENT", eventA.getId(), null, "Comment should roll back")))
                .isInstanceOf(RuntimeException.class);
        assertThat(commentRepository.findAll()).isEmpty();

        reset(outboxRepository);

        // 2. Outbox lease & retry backoff
        Instant now = Instant.now();
        InteractionNotificationOutboxDocument leasedByOther = outboxRepository.save(InteractionNotificationOutboxDocument.builder()
                .eventKey("k-leased").eventType("REVIEW_CREATED").recipientUserId("u-1")
                .aggregateId("agg-1").payload("{\"a\":1}").status(InteractionNotificationOutboxDocument.STATUS_PENDING)
                .retryCount(0).nextAttemptAt(now.minusSeconds(10)).leaseUntil(now.plusSeconds(30)).leaseToken("other-pod")
                .createdAt(now.minusSeconds(10)).build());
        InteractionNotificationOutboxDocument expiredLease = outboxRepository.save(InteractionNotificationOutboxDocument.builder()
                .eventKey("k-expired").eventType("REVIEW_CREATED").recipientUserId("u-2")
                .aggregateId("agg-2").payload("{\"a\":2}").status(InteractionNotificationOutboxDocument.STATUS_PENDING)
                .retryCount(0).nextAttemptAt(now.minusSeconds(10)).leaseUntil(now.minusSeconds(5)).leaseToken("dead-pod")
                .createdAt(now.minusSeconds(9)).build());

        // First run fails Kafka for expiredLease -> increments retryCount, sets backoff, clears lease
        when(kafkaTemplate.send(anyString(), eq("agg-2"), any()))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("Kafka down")));
        int sent1 = outboxPublisher.publishDue();
        assertThat(sent1).isZero();

        // leasedByOther must be untouched
        InteractionNotificationOutboxDocument leasedAfter = outboxRepository.findById(leasedByOther.getId()).orElseThrow();
        assertThat(leasedAfter.getLeaseToken()).isEqualTo("other-pod");
        assertThat(leasedAfter.getStatus()).isEqualTo(InteractionNotificationOutboxDocument.STATUS_PENDING);

        // expiredLease must have retryCount=1, nextAttemptAt > now, lease cleared
        InteractionNotificationOutboxDocument failedAfter = outboxRepository.findById(expiredLease.getId()).orElseThrow();
        assertThat(failedAfter.getRetryCount()).isEqualTo(1);
        assertThat(failedAfter.getNextAttemptAt()).isAfter(now.plusSeconds(1));
        assertThat(failedAfter.getLeaseUntil()).isNull();
        assertThat(failedAfter.getLeaseToken()).isNull();

        // Make due again and succeed Kafka
        failedAfter.setNextAttemptAt(Instant.now().minusSeconds(1));
        outboxRepository.save(failedAfter);
        when(kafkaTemplate.send(anyString(), eq("agg-2"), any()))
                .thenReturn(CompletableFuture.completedFuture(null));

        int sent2 = outboxPublisher.publishDue();
        assertThat(sent2).isEqualTo(1);
        InteractionNotificationOutboxDocument publishedDoc = outboxRepository.findById(expiredLease.getId()).orElseThrow();
        assertThat(publishedDoc.getStatus()).isEqualTo(InteractionNotificationOutboxDocument.STATUS_PUBLISHED);
        assertThat(publishedDoc.getPublishedAt()).isNotNull();
        assertThat(publishedDoc.getLeaseUntil()).isNull();
        assertThat(publishedDoc.getLeaseToken()).isNull();
    }

    @Test
    void reviewInvitationSchedulerRespectsMultiSlotCompletionCoiAndRetryReconciliation() {
        // Ongoing multi-showtime event: showtime 1 ended, showtime 2 still future -> MUST NOT trigger
        Event multiSlot = Event.builder()
                .title("Multi Slot Ongoing").primaryOrganizerId(orgA.getId())
                .organizers(new ArrayList<>(List.of(orgA))).createdBy("u-ownerA")
                .eventStatus(EventStatus.LIVE).isPrivate(false)
                .startTime(LocalDateTime.now().minusDays(1)).endTime(LocalDateTime.now().plusDays(2))
                .showtimes(new ArrayList<>()).build();
        multiSlot.getShowtimes().add(EventShowtime.builder()
                .event(multiSlot).name("Day 1").startTime(LocalDateTime.now().minusHours(8)).endTime(LocalDateTime.now().minusHours(2)).build());
        multiSlot.getShowtimes().add(EventShowtime.builder()
                .event(multiSlot).name("Day 2").startTime(LocalDateTime.now().plusDays(1)).endTime(LocalDateTime.now().plusDays(2)).build());
        multiSlot = events.save(multiSlot);

        // Completed event (already ended)
        Event completed = events.save(Event.builder()
                .title("Completed Event").primaryOrganizerId(orgA.getId())
                .organizers(new ArrayList<>(List.of(orgA))).createdBy("u-ownerA")
                .eventStatus(EventStatus.COMPLETED).isPrivate(false)
                .startTime(LocalDateTime.now().minusDays(3)).endTime(LocalDateTime.now().minusHours(3)).build());

        // u-alreadyReviewed has PUBLISHED review on completed event
        reviewRepository.save(ReviewDocument.builder()
                .eventId(completed.getId()).organizerId(orgA.getId()).userId("u-alreadyReviewed")
                .rating(5).status(ReviewStatus.PUBLISHED).createdAt(Instant.now()).build());

        // First poll: ticketAttendanceClient fails for completed event, returns attendee for eventA
        doReturn(List.of(
                new EventAttendeeRecord("u-eligibleA", "t-1", null, LocalDateTime.now().minusDays(1)),
                new EventAttendeeRecord("u-eligibleA", "t-2", null, LocalDateTime.now().minusDays(1)), // duplicate user
                new EventAttendeeRecord("u-mgrA", "t-3", null, LocalDateTime.now().minusDays(1)), // COI (active org member)
                new EventAttendeeRecord("u-revokedEvA", "t-4", null, LocalDateTime.now().minusDays(1)) // COI (revoked staff)
        )).when(ticketAttendanceClient).getEventAttendees(eventA.getId());
        doThrow(new RuntimeException("ticket-service timeout"))
                .when(ticketAttendanceClient).getEventAttendees(completed.getId());

        int firstCount = reviewInvitationScheduler.reconcileCompletedEvents(LocalDateTime.now());
        assertThat(firstCount).isEqualTo(1);
        verify(ticketAttendanceClient, never()).getEventAttendees(multiSlot.getId());
        assertThat(recipientsOf(outboxByType("REVIEW_ELIGIBLE_REMINDER"))).containsExactly("u-eligibleA");

        // Second poll: ticket-service recovers -> completed event reconciled, eventA not duplicated
        doReturn(List.of(
                new EventAttendeeRecord("u-alreadyReviewed", "t-5", null, LocalDateTime.now().minusHours(5)),
                new EventAttendeeRecord("u-eligibleComp", "t-6", null, LocalDateTime.now().minusHours(5))
        )).when(ticketAttendanceClient).getEventAttendees(completed.getId());
        int secondCount = reviewInvitationScheduler.reconcileCompletedEvents(LocalDateTime.now());
        assertThat(secondCount).isEqualTo(1); // u-eligibleA already in outbox (idempotent=false), only u-eligibleComp newly enqueued
        assertThat(recipientsOf(outboxByType("REVIEW_ELIGIBLE_REMINDER")))
                .containsExactlyInAnyOrder("u-eligibleA", "u-eligibleComp");
        assertThat(outboxByType("REVIEW_ELIGIBLE_REMINDER")).hasSize(2);
    }

    @Test
    void perAdminFanOutExcludesReporterOrSubmitterAndIncludesCommentAuthorType() throws Exception {
        // 1. Report created -> per-admin fan-out excluding reporter
        CommentItem qRoot = commentService.createComment(
                "u-asker", new CreateCommentRequest("EVENT", eventA.getId(), null, "Question for report"));
        CommentItem orgReply = commentService.replyToQuestionAsOrganizer(qRoot.id(), "u-mgrA", "Official staff reply");

        when(adminDirectoryClient.activeAdminIds(200)).thenReturn(List.of("admin-1", "admin-2", "u-repA"));
        ReportItem rep = reportAndModerationService.createReport(
                "u-repA", new CreateReportRequest("COMMENT", qRoot.id(), "SPAM", "Report spam"));
        List<InteractionNotificationOutboxDocument> repOutbox = outboxByType("INTERACTION_REPORT_CREATED");
        assertThat(recipientsOf(repOutbox)).containsExactlyInAnyOrder("admin-1", "admin-2");
        assertThat(repOutbox).extracting(InteractionNotificationOutboxDocument::getEventKey)
                .containsExactlyInAnyOrder(
                        "INTERACTION_REPORT_CREATED:" + rep.id() + ":admin-1",
                        "INTERACTION_REPORT_CREATED:" + rep.id() + ":admin-2");

        // Admin reporting with empty/unavailable directory -> must NOT fall back to "ADMIN" (no self-notification)
        when(adminDirectoryClient.activeAdminIds(200)).thenReturn(List.of());
        asAdmin("admin-1");
        reportAndModerationService.createReport(
                "admin-1", new CreateReportRequest("COMMENT", orgReply.id(), "OTHER", "Admin check"));
        assertThat(outboxByType("INTERACTION_REPORT_CREATED")).hasSize(2);
        SecurityContextHolder.clearContext();

        // 2. COMMENT_HIDDEN / COMMENT_RESTORED payload includes authorType (USER vs ORGANIZER)
        asAdmin("admin-1");
        reportAndModerationService.hideInteraction("COMMENT", qRoot.id(), "admin-1", "Hide customer question");
        reportAndModerationService.hideInteraction("COMMENT", orgReply.id(), "admin-1", "Hide organizer reply");
        reportAndModerationService.restoreInteraction("COMMENT", qRoot.id(), "admin-1", "Restore customer question");
        SecurityContextHolder.clearContext();

        List<InteractionNotificationOutboxDocument> hiddenMsgs = outboxByType("COMMENT_HIDDEN");
        assertThat(hiddenMsgs.stream().filter(o -> qRoot.id().equals(o.getAggregateId())).findFirst().orElseThrow())
                .satisfies(doc -> assertThat(json.readTree(doc.getPayload()).path("authorType").asText()).isEqualTo("USER"));
        assertThat(hiddenMsgs.stream().filter(o -> orgReply.id().equals(o.getAggregateId())).findFirst().orElseThrow())
                .satisfies(doc -> assertThat(json.readTree(doc.getPayload()).path("authorType").asText()).isEqualTo("ORGANIZER"));
        List<InteractionNotificationOutboxDocument> restoredMsgs = outboxByType("COMMENT_RESTORED");
        assertThat(restoredMsgs).isNotEmpty();
        assertThat(json.readTree(restoredMsgs.get(0).getPayload()).path("authorType").asText()).isEqualTo("USER");

        // 3. Blog SUBMITTED per-admin fan-out with self-exclusion & admin fallback suppression
        BlogPost post = new BlogPost();
        post.setSlug("blog-fanout-" + UUID.randomUUID().toString().substring(0, 6));
        post.setAuthorId("admin-1");
        post.setAuthorType(AuthorType.ORGANIZER);
        post.setOrganizerId("u-ownerA");
        post.setOrganizerProfileId(orgA.getId());
        post.setStatus(PostStatus.DRAFT);
        post = blogPosts.save(post);

        BlogRevision rev = new BlogRevision();
        rev.setPostId(post.getId());
        rev.setVersionNumber(1);
        rev.setTitle("Blog Fanout Title");
        rev.setContentJson("{\"type\":\"doc\",\"content\":[]}");
        rev.setCreatedBy("admin-1");
        rev.setStatus(RevisionStatus.PENDING_REVIEW);
        rev = blogRevisions.save(rev);

        when(adminDirectoryClient.activeAdminIds(200)).thenReturn(List.of("admin-1", "admin-2", "admin-3"));
        blogNotificationOutboxService.enqueueInTransaction(new BlogDomainEvent(
                BlogDomainEvent.Type.SUBMITTED, post.getId(), post.getSlug(), rev.getId(),
                "admin-1", "u-ownerA", "ORGANIZER", null, LocalDateTime.now()));

        List<BlogNotificationOutbox> blogSubmitted = blogOutboxRepository.findAll();
        assertThat(blogSubmitted).hasSize(2);
        assertThat(blogSubmitted).extracting(BlogNotificationOutbox::getEventKey)
                .containsExactlyInAnyOrder(
                        "blog:SUBMITTED:" + rev.getId() + ":v1:admin-2",
                        "blog:SUBMITTED:" + rev.getId() + ":v1:admin-3");

        // Directory unavailable when actor is platform admin -> no "ADMIN" fallback
        when(adminDirectoryClient.activeAdminIds(200)).thenThrow(new RuntimeException("user-service down"));
        asAdmin("admin-1");
        blogNotificationOutboxService.enqueueInTransaction(new BlogDomainEvent(
                BlogDomainEvent.Type.SUBMITTED, post.getId(), post.getSlug(), rev.getId(),
                "admin-1", "u-ownerA", "ORGANIZER", null, LocalDateTime.now()));
        assertThat(blogOutboxRepository.findAll()).hasSize(2);
    }

    @Test
    void reviewInvitationSchedulerEnforcesLookbackMaxEventsAndAttendeeBatching() {
        LocalDateTime now = LocalDateTime.now().withNano(0);
        // Old event outside 48h lookback -> ignored
        Event tooOld = events.save(Event.builder()
                .title("Too Old Event").primaryOrganizerId(orgA.getId())
                .organizers(new ArrayList<>(List.of(orgA))).createdBy("u-ownerA")
                .eventStatus(EventStatus.COMPLETED).isPrivate(false)
                .startTime(now.minusDays(5)).endTime(now.minusHours(72)).build());

        // Ongoing event with stale past event.endTime and a future showtime -> MUST NOT consume a batch slot
        Event ongoingStaleEnd = Event.builder()
                .title("Ongoing With Future Showtime").primaryOrganizerId(orgA.getId())
                .organizers(new ArrayList<>(List.of(orgA))).createdBy("u-ownerA")
                .eventStatus(EventStatus.LIVE).isPrivate(false)
                .startTime(now.minusDays(1)).endTime(now.minusHours(4)).showtimes(new ArrayList<>()).build();
        ongoingStaleEnd.getShowtimes().add(EventShowtime.builder()
                .event(ongoingStaleEnd).name("Future Slot").startTime(now.plusHours(1)).endTime(now.plusHours(5)).build());
        ongoingStaleEnd = events.save(ongoingStaleEnd);

        // Clear default events so we control exact candidates within window
        assignments.deleteAll();
        events.delete(eventA);
        events.delete(eventPrivate);

        // 3 eligible events inside 48h window, sorted deterministically by id asc
        Event ev1 = events.save(Event.builder()
                .title("Eligible 1").primaryOrganizerId(orgA.getId())
                .organizers(new ArrayList<>(List.of(orgA))).createdBy("u-ownerA")
                .eventStatus(EventStatus.COMPLETED).isPrivate(false)
                .startTime(now.minusHours(5)).endTime(now.minusHours(2)).build());
        Event ev2 = events.save(Event.builder()
                .title("Eligible 2").primaryOrganizerId(orgA.getId())
                .organizers(new ArrayList<>(List.of(orgA))).createdBy("u-ownerA")
                .eventStatus(EventStatus.COMPLETED).isPrivate(false)
                .startTime(now.minusHours(10)).endTime(now.minusHours(6)).build());
        // Event whose event.endTime is older than lookback, but final showtime ended inside lookback window
        Event ev3Showtime = Event.builder()
                .title("Eligible 3 Final Showtime").primaryOrganizerId(orgA.getId())
                .organizers(new ArrayList<>(List.of(orgA))).createdBy("u-ownerA")
                .eventStatus(EventStatus.LIVE).isPrivate(false)
                .startTime(now.minusDays(5)).endTime(now.minusHours(72)).showtimes(new ArrayList<>()).build();
        ev3Showtime.getShowtimes().add(EventShowtime.builder()
                .event(ev3Showtime).name("Encore").startTime(now.minusHours(4)).endTime(now.minusHours(1)).build());
        ev3Showtime = events.save(ev3Showtime);

        List<Event> ordered = java.util.stream.Stream.of(ev1, ev2, ev3Showtime)
                .sorted(Comparator.comparing(Event::getId))
                .toList();
        Event firstById = ordered.get(0);
        Event secondById = ordered.get(1);
        Event thirdById = ordered.get(2);

        // > attendeeBatchSize (200) attendees on firstById
        List<EventAttendeeRecord> batchAttendees = new ArrayList<>();
        for (int i = 0; i < 205; i++) {
            batchAttendees.add(new EventAttendeeRecord("u-batch-" + i, "tk-" + i, null, now.minusHours(3)));
        }

        // Tick 1 (maxEventsPerRun = 1): firstById fails -> cursor still advances so secondById & thirdById don't starve!
        when(ticketAttendanceClient.getEventAttendees(firstById.getId()))
                .thenThrow(new RuntimeException("transient ticket-service error"));
        when(ticketAttendanceClient.getEventAttendees(secondById.getId()))
                .thenReturn(List.of(new EventAttendeeRecord("u-mid-1", "tk-mid", null, now.minusHours(7))));
        when(ticketAttendanceClient.getEventAttendees(thirdById.getId()))
                .thenReturn(List.of(new EventAttendeeRecord("u-old-win", "tk-ow", null, now.minusHours(2))));

        assertThat(reviewInvitationScheduler.reconcileCompletedEvents(now, 48, 1)).isZero();
        verify(ticketAttendanceClient, times(1)).getEventAttendees(firstById.getId());
        verify(ticketAttendanceClient, never()).getEventAttendees(secondById.getId());
        verify(ticketAttendanceClient, never()).getEventAttendees(thirdById.getId());

        // Tick 2: advances to secondById (never repeats failed firstById before visiting remaining pages)
        assertThat(reviewInvitationScheduler.reconcileCompletedEvents(now, 48, 1)).isEqualTo(1);
        verify(ticketAttendanceClient, times(1)).getEventAttendees(secondById.getId());
        verify(ticketAttendanceClient, never()).getEventAttendees(thirdById.getId());

        // Tick 3: advances to thirdById (beyond page 1, final showtime ended within window)
        assertThat(reviewInvitationScheduler.reconcileCompletedEvents(now, 48, 1)).isEqualTo(1);
        verify(ticketAttendanceClient, times(1)).getEventAttendees(thirdById.getId());

        // Tick 4: wraps around to firstById after end of sweep and retries it successfully!
        reset(ticketAttendanceClient);
        when(ticketAttendanceClient.getEventAttendees(firstById.getId())).thenReturn(batchAttendees);
        assertThat(reviewInvitationScheduler.reconcileCompletedEvents(now, 48, 1)).isEqualTo(205);
        verify(ticketAttendanceClient, times(1)).getEventAttendees(firstById.getId());
        verify(ticketAttendanceClient, never()).getEventAttendees(tooOld.getId());
        verify(ticketAttendanceClient, never()).getEventAttendees(ongoingStaleEnd.getId());
        assertThat(outboxByType("REVIEW_ELIGIBLE_REMINDER")).hasSize(207);

        // Next full sweep across all 3 events -> durable outbox idempotency prevents duplicates
        when(ticketAttendanceClient.getEventAttendees(secondById.getId()))
                .thenReturn(List.of(new EventAttendeeRecord("u-mid-1", "tk-mid", null, now.minusHours(7))));
        when(ticketAttendanceClient.getEventAttendees(thirdById.getId()))
                .thenReturn(List.of(new EventAttendeeRecord("u-old-win", "tk-ow", null, now.minusHours(2))));
        assertThat(reviewInvitationScheduler.reconcileCompletedEvents(now, 48, 10)).isZero();
        assertThat(outboxByType("REVIEW_ELIGIBLE_REMINDER")).hasSize(207);
    }

    private void mockCheckedIn(String eventId, String userId, String ticketId) {
        when(ticketAttendanceClient.getEventUserAttendance(eventId, userId))
                .thenReturn(new AttendanceVerificationResponse(true, true, false,
                        List.of(new CheckedInTicketRecord(ticketId, null, LocalDateTime.now().minusHours(3), "PRIMARY", false))));
    }

    private static void asAdmin(String userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId, "n/a", List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
    }

    private List<InteractionNotificationOutboxDocument> outboxByType(String eventType) {
        return outboxRepository.findAll().stream()
                .filter(o -> eventType.equals(o.getEventType()))
                .toList();
    }

    private static List<String> recipientsOf(List<InteractionNotificationOutboxDocument> docs) {
        return docs.stream().map(InteractionNotificationOutboxDocument::getRecipientUserId).toList();
    }
}
