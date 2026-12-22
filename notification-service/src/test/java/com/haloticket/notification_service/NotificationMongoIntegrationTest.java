package com.haloticket.notification_service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.notification_service.client.RecipientDirectory;
import com.haloticket.notification_service.client.AnnouncementDirectoryClient.RecipientContact;
import com.haloticket.notification_service.client.TicketOwnerClient.Ownership;
import com.haloticket.notification_service.client.AnnouncementScanClient;
import com.haloticket.notification_service.client.EventAnnouncementScopeClient;
import com.haloticket.notification_service.client.EventAnnouncementScopeClient.EventScope;
import com.haloticket.notification_service.config.DataInitializer;
import com.haloticket.notification_service.dto.request.AnnouncementRequest;
import com.haloticket.notification_service.dto.request.AnnouncementTarget;
import com.haloticket.notification_service.dto.request.AnnouncementRequest.Audience;
import com.haloticket.notification_service.dto.request.AnnouncementRequest.Kind;
import com.haloticket.notification_service.dto.request.OrganizerAnnouncementRequest.*;
import com.haloticket.notification_service.dto.response.AnnouncementScan;
import com.haloticket.notification_service.entity.AdminAnnouncement;
import com.haloticket.notification_service.entity.AnnouncementRecipient;
import com.haloticket.notification_service.entity.Notification;
import com.haloticket.notification_service.entity.NotificationTemplate;
import com.haloticket.notification_service.enums.InboxCategory;
import com.haloticket.notification_service.enums.NotificationChannel;
import com.haloticket.notification_service.enums.InboxChannel;
import com.haloticket.notification_service.enums.NotificationVisibility;
import com.haloticket.notification_service.enums.AnnouncementCategory;
import com.haloticket.notification_service.enums.NotificationSource;
import com.haloticket.notification_service.enums.NotificationPriority;
import com.haloticket.notification_service.enums.NotificationStatus;
import com.haloticket.notification_service.event.BlogNotificationListener;
import com.haloticket.notification_service.event.InteractionNotificationListener;
import com.haloticket.notification_service.event.NotificationEmailSender;
import com.haloticket.notification_service.event.PayoutNotificationListener;
import com.haloticket.notification_service.event.NotificationEvent;
import com.haloticket.notification_service.repository.AnnouncementStore;
import com.haloticket.notification_service.repository.NotificationRepository;
import com.haloticket.notification_service.repository.NotificationTemplateRepository;
import com.haloticket.notification_service.repository.NotificationUpdates;
import com.haloticket.notification_service.service.AdminAnnouncementService;
import com.haloticket.notification_service.service.AdminAnnouncementWorker;
import com.haloticket.notification_service.service.NotificationService.GroupedContent;
import com.haloticket.notification_service.service.OrganizerAnnouncementService;
import com.haloticket.notification_service.service.OrganizerRecipients;
import com.haloticket.notification_service.service.impl.NotificationServiceImpl;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.bson.Document;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory;
import org.springframework.http.HttpStatus;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "NOTIFICATION_TEST_MONGODB_URI", matches = ".+")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NotificationMongoIntegrationTest {
    private MongoClient client;
    private MongoTemplate mongo;
    private NotificationRepository repository;
    private NotificationUpdates inbox;
    private AnnouncementStore jobs;
    private AdminAnnouncementService announcements;
    private RecipientDirectory directory;
    private SimpMessagingTemplate stomp;
    private NotificationEmailSender emailSender;
    private NotificationServiceImpl notifications;
    private AdminAnnouncementWorker worker;

    @BeforeAll
    void connect() {
        client = MongoClients.create(System.getenv("NOTIFICATION_TEST_MONGODB_URI"));
        mongo = new MongoTemplate(client, "notification_test_" + UUID.randomUUID().toString().replace("-", ""));
        new DataInitializer(mongo).afterPropertiesSet();

        var factory = new MongoRepositoryFactory(mongo);
        repository = factory.getRepository(NotificationRepository.class);
        var templates = factory.getRepository(NotificationTemplateRepository.class);
        inbox = new NotificationUpdates(mongo);
        jobs = new AnnouncementStore(mongo);
        announcements = new AdminAnnouncementService(jobs);
        directory = mock(RecipientDirectory.class);
        stomp = mock(SimpMessagingTemplate.class);
        emailSender = mock(NotificationEmailSender.class);
        notifications = new NotificationServiceImpl(repository, templates, new ObjectMapper(), inbox, directory, stomp);
        worker = new AdminAnnouncementWorker(jobs, directory, notifications, new OrganizerRecipients(directory), emailSender);
    }

    @BeforeEach
    void clearDocuments() {
        mongo.remove(new Query(), Notification.class);
        mongo.remove(new Query(), AnnouncementRecipient.class);
        mongo.remove(new Query(), AdminAnnouncement.class);
        reset(directory, stomp, emailSender);
    }

    @AfterAll
    void close() {
        if (client == null) return;
        try {
            if (mongo != null) mongo.getDb().drop();
        } finally {
            client.close();
        }
    }

    @Test
    void payoutReplayPublishesOncePerInboxAndMailsOnlyTheOwner() throws Exception {
        when(directory.canonicalIdOrAlias("ADMIN")).thenReturn("ADMIN");
        when(directory.canonicalIdOrAlias("owner")).thenReturn("org");
        when(directory.recipientContacts(List.of("org"))).thenReturn(Map.of("org",
                new RecipientContact("org", "org@example.test", "BTC")));
        var listener = new PayoutNotificationListener(new ObjectMapper(), notifications, directory, emailSender, mongo);
        String payload = """
                {"changeId":"test-1","payoutId":"withdraw-42","organizerId":"owner","amount":500000,"status":"REQUESTED"}
                """;
        for (int i = 0; i < 2; i++) {
            listener.inbox(payload);
            listener.email(payload);
        }
        assertThat(repository.findAll()).extracting(Notification::getUserId).containsExactlyInAnyOrder("ADMIN", "org");
        verify(stomp).convertAndSend(eq("/topic/admin-notifications"), any(Object.class));
        verify(stomp).convertAndSend(eq("/topic/user-notifications/org"), any(Object.class));
        verify(emailSender).sendPayoutConfirmation(eq("org@example.test"), eq("BTC"), anyString(), contains("500.000"), eq("withdraw-42"));
    }

    @Test
    void existingStringIdsDatesAndCustomTemplatesSurviveRestart() {
        String fixedId = "ntpl-ticket-confirmation-email";
        mongo.updateFirst(id(fixedId), Update.update("subjectTemplate", "Edited subject"), NotificationTemplate.class);
        new DataInitializer(mongo).afterPropertiesSet();
        assertThat(mongo.findById(fixedId, NotificationTemplate.class).getSubjectTemplate()).isEqualTo("Edited subject");

        String legacyId = "507f1f77bcf86cd799439011";
        Instant utc = Instant.parse("2026-11-25T03:15:01.123Z");
        mongo.getCollection("notifications").insertOne(new Document("_id", legacyId)
                .append("userId", "kc-owner").append("templateId", fixedId).append("createdAt", Date.from(utc))
                .append("channel", "EMAIL").append("status", "SENT").append("readStatus", null));
        assertThat(repository.findById(legacyId)).isPresent();
        var item = notifications.getUserNotifications(List.of("kc-owner", "u-owner")).getFirst();
        assertThat(item.getTemplateId()).isEqualTo(fixedId);
        assertThat(item.getCreatedAt()).isEqualTo(LocalDateTime.parse("2026-11-25T10:15:01.123"));
        assertThat(item.getReadStatus()).isNull();
        assertThat(item.getPriority()).isEqualTo(NotificationPriority.NORMAL);
    }

    @Test
    void concurrentReplayCannotDuplicateOrResurrectADeletedItem() throws Exception {
        when(directory.canonicalIdOrAlias("kc-owner")).thenReturn("u-owner");
        var event = new NotificationEvent("event-1", null, "kc-owner", "a@example.test", NotificationChannel.EMAIL,
                Map.of(), null);
        try (var calls = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = calls.submit(() -> notifications.processEvent(event));
            var second = calls.submit(() -> notifications.processEvent(event));
            assertThat(first.get().getId()).isEqualTo(second.get().getId());
        }

        var item = notifications.getUserNotifications(List.of("u-owner")).getFirst();
        assertThatThrownBy(() -> notifications.delete(item.getId(), List.of("u-other")))
                .hasMessageContaining("Notification not found");
        notifications.delete(item.getId(), List.of("kc-owner", "u-owner"));
        notifications.delete(item.getId(), List.of("u-owner"));
        assertThat(notifications.processEvent(event).getId()).isEqualTo(item.getId());
        assertThat(notifications.getUserNotifications(List.of("u-owner"))).isEmpty();
        assertThat(repository.count()).isEqualTo(1);
        verify(stomp).convertAndSend(eq("/topic/user-notifications/u-owner"), any(Object.class));
        var document = mongo.getCollection("notifications").find(new Document("_id", item.getId())).first();
        assertThat(document.get("createdAt")).isInstanceOf(Date.class);
        assertThat(document.get("deletedAt")).isInstanceOf(Date.class);
        assertThat(document).containsEntry("templateId", null);
    }

    @Test
    void readAllUsesBothAliasesAndLeavesNewAndDeletedItemsAlone() {
        Instant cutoff = Instant.parse("2026-11-25T03:00:00Z");
        insert("old-subject", "kc-owner", cutoff.minusMillis(1), null);
        insert("old-account", "u-owner", cutoff.minusMillis(1), null);
        insert("new-account", "u-owner", cutoff.plusMillis(1), null);
        insert("deleted", "u-owner", cutoff.minusMillis(1), cutoff);
        insert("admin", "ADMIN", cutoff.minusMillis(1), null);

        var result = inbox.markAllRead(List.of("u-owner", "kc-owner"), cutoff);
        assertThat(result).extracting(Notification::getId).containsExactly("new-account", "old-subject", "old-account");
        assertThat(result).extracting(Notification::getReadStatus).containsExactly(null, true, true);
        assertThat(inbox.markRead("deleted", List.of("u-owner"))).isNull();
        assertThat(inbox.softDelete("admin", List.of("ADMIN"))).isFalse();
        assertThat(repository.findById("deleted").orElseThrow().getReadStatus()).isNull();
    }

    @Test
    void emailAndReadUpdatesDoNotOverwriteOneAnother() throws Exception {
        insert("item", "u-owner", Instant.now(), null);
        try (var calls = Executors.newVirtualThreadPerTaskExecutor()) {
            var read = calls.submit(() -> inbox.markRead("item", List.of("u-owner")));
            var sent = calls.submit(() -> notifications.markAsSent("item"));
            assertThat(read.get().getReadStatus()).isTrue();
            assertThat(sent.get().getStatus()).isEqualTo(NotificationStatus.SENT);
        }
        var saved = repository.findById("item").orElseThrow();
        assertThat(saved.getReadStatus()).isTrue();
        assertThat(saved.getSentAt()).isNotNull();
        assertThat(saved.getStatus()).isEqualTo(NotificationStatus.SENT);
    }

    @Test
    void allAccountsArePagedAndRequestReplayIsScopedToTheAdmin() {
        var request = request(new Audience(Kind.ALL, null, null));
        var job = announcements.enqueue("admin-1", request);
        assertThat(announcements.enqueue("admin-1", request).id()).isEqualTo(job.id());
        assertThatThrownBy(() -> announcements.enqueue("admin-1",
                new AnnouncementRequest(request.requestId(), "Different", request.message(), request.priority(), request.audience())))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        failure -> assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));

        var firstPage = IntStream.range(0, 200).mapToObj(i -> "user-%03d".formatted(i)).toList();
        when(directory.activeAccounts(any(), eq(""), eq(200))).thenReturn(firstPage);
        when(directory.activeAccounts(any(), eq("user-199"), eq(200))).thenReturn(List.of("user-200"));
        worker.runNext();
        var result = announcements.get(job.id());
        assertThat(result.status()).isEqualTo(AdminAnnouncement.Status.COMPLETED);
        assertThat(result.recipientCount()).isEqualTo(201);
        assertThat(result.deliveredCount()).isEqualTo(201);
        assertThat(repository.count()).isEqualTo(201);
        var personal = notifications.getUserNotifications(List.of("user-200")).getFirst();
        assertThat(personal.getPriority()).isEqualTo(NotificationPriority.URGENT);
        assertThat(personal.getChannel()).isEqualTo(NotificationChannel.PUSH);
        assertThat(personal.getUserId()).isEqualTo("user-200");
        verify(stomp, never()).convertAndSend(eq("/topic/admin-notifications"), any(Object.class));
        assertThat(announcements.enqueue("admin-2", request).id()).isNotEqualTo(job.id());
    }

    @Test
    void emailIsQueuedAfterInboxAndAnExpiredEmailLeaseResumesWithoutRepeatingRecordedSends() throws Exception {
        var job = announcements.enqueue("admin-1", new AnnouncementRequest(UUID.randomUUID().toString(),
                "Maintenance", "Delivery started", NotificationPriority.NORMAL, new Audience(Kind.ALL, null, null), true));
        when(directory.activeAccounts(any(), eq(""), eq(200))).thenReturn(List.of("user-1", "user-2", "user-3"));
        when(directory.recipientContacts(List.of("user-2", "user-3"))).thenReturn(Map.of(
                "user-2", new RecipientContact("user-2", "user-2@example.test", "User 2")));

        worker.runNext();
        verifyNoInteractions(emailSender);
        assertThat(announcements.get(job.id()).status()).isEqualTo(AdminAnnouncement.Status.PROCESSING);
        assertThat(announcements.get(job.id()).deliveredCount()).isEqualTo(3);
        assertThat(jobs.claim()).isNull();

        var claimed = jobs.claimEmail();
        assertThat(claimed).isNotNull();
        assertThat(jobs.claimEmail()).isNull();
        var recipients = jobs.pendingEmailRecipients(claimed, 50);
        jobs.markEmailSent(recipients.getFirst());
        mongo.updateFirst(id(job.id()), Update.update("leaseUntil", Instant.now().minusSeconds(1)), AdminAnnouncement.class);

        var smtpStarted = new CountDownLatch(1);
        var smtpRelease = new CountDownLatch(1);
        doAnswer(call -> {
            smtpStarted.countDown();
            assertThat(smtpRelease.await(10, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(emailSender).sendAdminAnnouncement(eq("user-2@example.test"), anyString(), anyString(), anyString(), any());
        try (var executor = Executors.newSingleThreadExecutor()) {
            var mail = executor.submit(worker::runNextEmail);
            try {
                assertThat(smtpStarted.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(announcements.get(job.id()).status()).isEqualTo(AdminAnnouncement.Status.PROCESSING);

                when(directory.activeAccount(eq("user-4"), any())).thenReturn("user-4");
                var next = announcements.enqueue("admin-1", request(new Audience(Kind.USER, "user-4", null)));
                worker.runNext();
                assertThat(announcements.get(next.id()).status()).isEqualTo(AdminAnnouncement.Status.COMPLETED);
            } finally {
                smtpRelease.countDown();
            }
            mail.get(10, TimeUnit.SECONDS);
        }

        var result = announcements.get(job.id());
        assertThat(result.status()).isEqualTo(AdminAnnouncement.Status.COMPLETED);
        assertThat(result.emailDeliveredCount()).isEqualTo(2L);
        assertThat(result.emailFailedCount()).isEqualTo(1L);
        assertThat(repository.count()).isEqualTo(4);
        verify(emailSender).sendAdminAnnouncement("user-2@example.test", "User 2", "Maintenance", "Delivery started", NotificationPriority.NORMAL);
        verifyNoMoreInteractions(emailSender);
    }

    @Test
    void reclaimedLeaseResumesFrozenRecipientsAndCountsAnAlreadyStoredDelivery() {
        var request = request(new Audience(Kind.EVENT_ORGANIZING_TEAM, null, "event"));
        var job = announcements.enqueue("admin-1", request);
        var claimed = jobs.claim();
        jobs.addRecipients(claimed, List.of("owner", "member", "member"));
        assertThat(jobs.sealSnapshot(claimed, 2)).isTrue();
        notifications.deliverAnnouncement(job.id(), "owner", "Title", "Message", NotificationPriority.URGENT);
        mongo.updateFirst(id(job.id()), Update.update("leaseUntil", Instant.now().minusSeconds(1)), AdminAnnouncement.class);

        assertThat(announcements.get(job.id()).deliveredCount()).isEqualTo(1);
        worker.runNext();

        assertThat(announcements.get(job.id()).status()).isEqualTo(AdminAnnouncement.Status.COMPLETED);
        assertThat(announcements.get(job.id()).deliveredCount()).isEqualTo(2);
        assertThat(repository.count()).isEqualTo(2);
        verifyNoInteractions(directory);
        verify(stomp).convertAndSend(eq("/topic/user-notifications/owner"), any(Object.class));
        verify(stomp).convertAndSend(eq("/topic/user-notifications/member"), any(Object.class));
    }

    @Test
    void eventTeamFiltersAccountsThroughTheActiveDirectoryAndUserAudienceStaysPersonal() {
        var team = announcements.enqueue("admin", request(new Audience(Kind.EVENT_ORGANIZING_TEAM, null, "event")));
        when(directory.eventTeam(eq("event"), any(), eq(""), eq(200))).thenReturn(List.of("missing", "owner"));
        when(directory.activeMatches(any(), eq(List.of("missing", "owner")))).thenReturn(List.of("owner"));
        worker.runNext();
        assertThat(announcements.get(team.id()).recipientCount()).isEqualTo(1);
        assertThat(notifications.getUserNotifications(List.of("missing"))).isEmpty();

        var personal = announcements.enqueue("admin", request(new Audience(Kind.USER, "member", null)));
        when(directory.activeAccount(eq("member"), any())).thenReturn("member");
        worker.runNext();
        assertThat(announcements.get(personal.id()).deliveredCount()).isEqualTo(1);
        assertThat(notifications.getUserNotifications(List.of("owner"))).hasSize(1);
        assertThat(notifications.getUserNotifications(List.of("member"))).hasSize(1);
    }

    @Test
    void organizerWorkflowHasRevisionHistoryAndCannotDeliverBeforeApprovalOrDuplicateAfterLeaseRecovery() {
        var events = mock(EventAnnouncementScopeClient.class);
        when(events.scope("event", "Bearer caller")).thenReturn(new EventScope("event", "Trusted event", "owner", "MANAGER"));
        var scanner = mock(AnnouncementScanClient.class);
        when(scanner.scan(anyString(), anyString())).thenReturn(AnnouncementScan.unavailable());
        var organizer = new OrganizerAnnouncementService(jobs, events, scanner, new OrganizerRecipients(directory));
        when(directory.ticketOwners("event", "owner", "", "", "", 200))
                .thenReturn(List.of(new Ownership("buyer", true, false)));
        when(directory.activeBuyerMatches(any(), eq(List.of("buyer")))).thenReturn(List.of("buyer"));
        var request = new Submit(UUID.randomUUID(), "Original [title]", "Original message", AnnouncementCategory.PROMOTION);
        var submitted = organizer.submit("event", "Bearer caller", request);
        assertThat(submitted.status()).isEqualTo(AdminAnnouncement.Status.PENDING_REVIEW);
        assertThat(submitted.revision()).isEqualTo(1);
        assertThat(submitted.eventTitle()).isEqualTo("Trusted event");
        assertThat(organizer.pending("[TITLE]", 0, 20).total()).isEqualTo(1);
        assertThat(organizer.pending(".*", 0, 20).total()).isZero();
        worker.runNext();
        verifyNoInteractions(stomp);
        assertThat(repository.count()).isZero();

        assertThatThrownBy(() -> organizer.review(submitted.id(), "admin", new Review(1, Action.REQUEST_CHANGES, "  ")))
                .isInstanceOf(IllegalArgumentException.class);
        var changes = organizer.review(submitted.id(), "admin", new Review(1, Action.REQUEST_CHANGES, "Clarify date"));
        assertThat(changes.reviewReason()).isEqualTo("Clarify date");
        assertThat(organizer.pending("", 0, 20).total()).isZero();
        assertThatThrownBy(() -> organizer.resubmit("event", submitted.id(), "Bearer caller",
                new Resubmit(1, "Stale", "Message", AnnouncementCategory.REMINDER)))
                .isInstanceOfSatisfying(ResponseStatusException.class, failure ->
                        assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        var revised = organizer.resubmit("event", submitted.id(), "Bearer caller",
                new Resubmit(changes.revision(), "Revised title", "Revised message", AnnouncementCategory.REMINDER));
        assertThat(revised.revision()).isEqualTo(3);
        assertThat(revised.reviewReason()).isNull();
        assertThat(organizer.submit("event", "Bearer caller", request).id()).isEqualTo(submitted.id());
        verify(scanner, times(2)).scan(anyString(), anyString());
        assertThatThrownBy(() -> organizer.review(submitted.id(), "admin", new Review(1, Action.APPROVE, null)))
                .isInstanceOfSatisfying(ResponseStatusException.class, failure ->
                        assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        worker.runNext();
        assertThat(repository.count()).isZero();

        var approved = organizer.review(submitted.id(), "admin", new Review(revised.revision(), Action.APPROVE, null));
        assertThat(approved.status()).isEqualTo(AdminAnnouncement.Status.QUEUED);
        var claimed = jobs.claim();
        assertThat(claimed.getHistory()).extracting(AdminAnnouncement.ReviewEntry::reason)
                .containsExactly(null, "Clarify date", null, null);
        jobs.addRecipients(claimed, List.of("buyer", "buyer"));
        assertThat(jobs.countStagedRecipients(claimed)).isEqualTo(1);
        assertThat(jobs.sealSnapshot(claimed, 1)).isTrue();
        notifications.deliverOrganizerAnnouncement(claimed, "buyer");
        mongo.updateFirst(id(submitted.id()), Update.update("leaseUntil", Instant.now().minusSeconds(1)), AdminAnnouncement.class);
        worker.runNext();

        var finished = organizer.list("event", "Bearer caller", 0, 20).items().getFirst();
        assertThat(finished.status()).isEqualTo(AdminAnnouncement.Status.COMPLETED);
        assertThat(finished.recipientCount()).isEqualTo(1);
        assertThat(finished.deliveredCount()).isEqualTo(1);
        assertThat(repository.count()).isEqualTo(1);
        var item = notifications.getUserNotifications(List.of("buyer")).getFirst();
        assertThat(item.getSource()).isEqualTo(NotificationSource.ORGANIZER);
        assertThat(item.getType()).isEqualTo("ORGANIZER_ANNOUNCEMENT");
        assertThat(item.getEventId()).isEqualTo("event");
        assertThat(item.getEventTitle()).isEqualTo("Trusted event");
        assertThat(item.getCategory()).isEqualTo(AnnouncementCategory.REMINDER);
        verify(stomp).convertAndSend(eq("/topic/user-notifications/buyer"), any(Object.class));
    }

    @Test
    void approvedBuyerAudienceFiltersInactiveAccountsAndRejectedAnnouncementsRemainUnclaimable() {
        var events = mock(EventAnnouncementScopeClient.class);
        when(events.scope("event", "Bearer caller")).thenReturn(new EventScope("event", "Event", "owner", "OWNER"));
        var scanner = mock(AnnouncementScanClient.class);
        var organizer = new OrganizerAnnouncementService(jobs, events, scanner, new OrganizerRecipients(directory));
        when(directory.ticketOwners("event", "owner", "", "", "", 200))
                .thenReturn(List.of(new Ownership("active", true, false), new Ownership("inactive", false, true)));
        when(directory.activeBuyerMatches(any(), eq(List.of("active", "inactive")))).thenReturn(List.of("active"));
        var rejected = organizer.submit("event", "Bearer caller",
                new Submit(UUID.randomUUID(), "Rejected", "Message", AnnouncementCategory.EVENT_UPDATE));
        assertThat(organizer.review(rejected.id(), "admin", new Review(1, Action.REJECT, "Policy")).status())
                .isEqualTo(AdminAnnouncement.Status.REJECTED);
        assertThat(jobs.findById(rejected.id()).getHistory().getLast().reason()).isEqualTo("Policy");
        var accepted = organizer.submit("event", "Bearer caller",
                new Submit(UUID.randomUUID(), "Accepted", "Message", AnnouncementCategory.EVENT_UPDATE));
        organizer.review(accepted.id(), "admin", new Review(1, Action.APPROVE, null));
        worker.runNext();
        assertThat(jobs.findById(rejected.id()).getStatus()).isEqualTo(AdminAnnouncement.Status.REJECTED);
        assertThat(jobs.findById(accepted.id()).getStatus()).isEqualTo(AdminAnnouncement.Status.COMPLETED);
        assertThat(notifications.getUserNotifications(List.of("inactive"))).isEmpty();
        assertThat(notifications.getUserNotifications(List.of("active"))).hasSize(1);
    }

    @Test
    void staffSnapshotsAreRevalidatedAndStaffRemainsPrivateInInboxAndStomp() {
        var events = mock(EventAnnouncementScopeClient.class);
        when(events.scope("event", "Bearer caller")).thenReturn(new EventScope("event", "Event", "owner", "OWNER"));
        var scanner = mock(AnnouncementScanClient.class);
        var organizer = new OrganizerAnnouncementService(jobs, events, scanner, new OrganizerRecipients(directory));
        var target = new AnnouncementTarget(AnnouncementTarget.Group.STAFF, AnnouncementTarget.Scope.MEMBER,
                null, null, null, "member");
        when(directory.announcementStaff(eq("event"), eq("owner"), any(), isNull(), eq("member"), eq(""), eq(200)))
                .thenReturn(List.of("member"));
        when(directory.activeMatches(any(), eq(List.of("member")))).thenReturn(List.of("member"), List.of(),
                List.of("member"), List.of("member"));
        var stale = organizer.submit("event", "Bearer caller",
                new Submit(UUID.randomUUID(), "Stale", "Message", AnnouncementCategory.INTERNAL, target, 1L));
        worker.runNext();
        assertThat(jobs.findById(stale.id()).getErrorCode()).isEqualTo("RECIPIENT_COUNT_CHANGED");
        assertThat(repository.count()).isZero();

        var sent = organizer.submit("event", "Bearer caller",
                new Submit(UUID.randomUUID(), "Private", "Message", AnnouncementCategory.INTERNAL, target, 1L));
        assertThat(organizer.pending("", 0, 20).total()).isZero();
        assertThatThrownBy(() -> organizer.review(sent.id(), "admin", new Review(1, Action.APPROVE, null)))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        failure -> assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
        worker.runNext();
        insert("legacy", "member", Instant.now().minusSeconds(1), null);
        var aliases = List.of("member");
        assertThat(inbox.inbox(aliases, InboxChannel.ALL)).hasSize(2);
        assertThat(inbox.inbox(aliases, InboxChannel.PUBLIC)).extracting(Notification::getId).containsExactly("legacy");
        var item = notifications.getUserNotifications(aliases, InboxChannel.STAFF).getFirst();
        assertThat(item.getVisibility()).isEqualTo(NotificationVisibility.STAFF);
        assertThat(item.getEventId()).isEqualTo("event");
        assertThat(item.getReadStatus()).isFalse();
        inbox.markAllRead(aliases, Instant.now().plusSeconds(1), InboxChannel.PUBLIC);
        assertThat(inbox.inbox(aliases, InboxChannel.STAFF).getFirst().getReadStatus()).isFalse();
        assertThat(notifications.markAsRead(item.getId(), aliases).getReadStatus()).isTrue();
        assertThat(inbox.inbox(List.of("other"), InboxChannel.ALL)).isEmpty();
        verify(stomp).convertAndSend(eq("/topic/staff-notifications/member"), any(Object.class));
        verify(stomp, never()).convertAndSend(eq("/topic/user-notifications/member"), any(Object.class));
        verifyNoInteractions(scanner);
    }

    @Test
    void concurrentAggregationNeverLosesUpdatesAndReplayAfterMergeReadAndDeleteIsIdempotent() throws Exception {
        when(directory.canonicalIdOrAlias("kc-author")).thenReturn("u-author");
        int totalEvents = 20;
        try (var calls = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<com.haloticket.notification_service.dto.response.NotificationResponse>> futures = IntStream.range(0, totalEvents)
                    .mapToObj(i -> calls.submit(() -> notifications.publishAggregatedEvent(
                            "like-evt-" + i,
                            "kc-author",
                            "BLOG_COMMENT_LIKED:c-1",
                            "BLOG_COMMENT_LIKED",
                            "org-1",
                            "Halo Live",
                            "Hậu trường",
                            "Actor-" + (i % 7),
                            Map.of("postId", "p-1", "commentId", "c-1"),
                            (count, actors) -> new GroupedContent(
                                    "Có " + count + " lượt thích",
                                    actors.size() + " người đã thích")
                    )))
                    .toList();
            for (var future : futures) {
                future.get();
            }
        }

        assertThat(repository.count()).isEqualTo(1);
        var grouped = repository.findAll().getFirst();
        assertThat(grouped.getUserId()).isEqualTo("u-author");
        assertThat(grouped.getGroupKey()).isEqualTo("BLOG_COMMENT_LIKED:c-1");
        assertThat(grouped.getActiveGroup()).isTrue();
        assertThat(grouped.getAggregatedCount()).isEqualTo(totalEvents);
        assertThat(grouped.getAggregatedEventIds()).hasSize(totalEvents);
        assertThat(grouped.getAggregatedActors()).hasSize(5);
        assertThat(grouped.getInboxCategory()).isEqualTo(InboxCategory.INTERACTION);
        assertThat(repository.findByAggregatedEventIdsContaining("like-evt-7")).isPresent();
        verify(stomp, times(totalEvents)).convertAndSend(eq("/topic/user-notifications/u-author"), any(Object.class));

        // 1. Phát lại sau khi gộp -> không đếm trùng, không phát thêm STOMP
        reset(stomp);
        var replayMerged = notifications.publishAggregatedEvent(
                "like-evt-5", "kc-author", "BLOG_COMMENT_LIKED:c-1", "BLOG_COMMENT_LIKED",
                "org-1", "Halo Live", "Hậu trường", "Actor-5", Map.of(),
                (count, actors) -> new GroupedContent("T", "M"));
        assertThat(replayMerged.getId()).isEqualTo(grouped.getId());
        assertThat(replayMerged.getAggregatedCount()).isEqualTo(totalEvents);
        verifyNoInteractions(stomp);

        // 2. Đánh dấu đã đọc rồi phát lại cùng sự kiện -> giữ nguyên đã đọc, không đếm trùng
        assertThat(notifications.markAsRead(grouped.getId(), List.of("u-author")).getReadStatus()).isTrue();
        var replayAfterRead = notifications.publishAggregatedEvent(
                "like-evt-9", "kc-author", "BLOG_COMMENT_LIKED:c-1", "BLOG_COMMENT_LIKED",
                "org-1", "Halo Live", "Hậu trường", "Actor-2", Map.of(),
                (count, actors) -> new GroupedContent("T", "M"));
        assertThat(replayAfterRead.getReadStatus()).isTrue();
        assertThat(replayAfterRead.getAggregatedCount()).isEqualTo(totalEvents);
        verifyNoInteractions(stomp);

        // 3. Sự kiện mới sau khi đã đọc -> cập nhật cùng bản ghi, chuyển lại chưa đọc và phát STOMP
        var afterReadNew = notifications.publishAggregatedEvent(
                "like-evt-20", "kc-author", "BLOG_COMMENT_LIKED:c-1", "BLOG_COMMENT_LIKED",
                "org-1", "Halo Live", "Hậu trường", "Actor-New", Map.of(),
                (count, actors) -> new GroupedContent("Có " + count + " lượt thích", "Updated"));
        assertThat(afterReadNew.getId()).isEqualTo(grouped.getId());
        assertThat(afterReadNew.getAggregatedCount()).isEqualTo(totalEvents + 1);
        assertThat(afterReadNew.getReadStatus()).isFalse();
        verify(stomp, times(1)).convertAndSend(eq("/topic/user-notifications/u-author"), any(Object.class));

        // 4. Xóa mềm rồi phát lại eventId cũ -> không khôi phục bản ghi đã xóa
        reset(stomp);
        notifications.delete(grouped.getId(), List.of("u-author"));
        var replayAfterDelete = notifications.publishAggregatedEvent(
                "like-evt-20", "kc-author", "BLOG_COMMENT_LIKED:c-1", "BLOG_COMMENT_LIKED",
                "org-1", "Halo Live", "Hậu trường", "Actor-New", Map.of(),
                (count, actors) -> new GroupedContent("T", "M"));
        assertThat(replayAfterDelete.getId()).isEqualTo(grouped.getId());
        assertThat(notifications.getUserNotifications(List.of("u-author"))).isEmpty();
        verifyNoInteractions(stomp);

        // 5. Sự kiện mới sau khi xóa mềm -> tạo bản ghi mới, bản ghi cũ vẫn giữ trạng thái xóa
        var freshAfterDelete = notifications.publishAggregatedEvent(
                "like-evt-21", "kc-author", "BLOG_COMMENT_LIKED:c-1", "BLOG_COMMENT_LIKED",
                "org-1", "Halo Live", "Hậu trường", "FreshActor", Map.of(),
                (count, actors) -> new GroupedContent("Lượt thích mới", "FreshActor"));
        assertThat(freshAfterDelete.getId()).isNotEqualTo(grouped.getId());
        assertThat(freshAfterDelete.getAggregatedCount()).isEqualTo(1);
        assertThat(repository.count()).isEqualTo(2);
        assertThat(notifications.getUserNotifications(List.of("u-author"))).hasSize(1);
        verify(stomp, times(1)).convertAndSend(eq("/topic/user-notifications/u-author"), any(Object.class));

        // 6. Hết cửa sổ gộp (> 15 phút) -> đóng nhóm cũ và tạo bản ghi mới
        mongo.updateFirst(id(freshAfterDelete.getId()),
                Update.update("windowStartAt", Instant.now().minus(16, ChronoUnit.MINUTES)), Notification.class);
        var afterExpiry = notifications.publishAggregatedEvent(
                "like-evt-22", "kc-author", "BLOG_COMMENT_LIKED:c-1", "BLOG_COMMENT_LIKED",
                "org-1", "Halo Live", "Hậu trường", "AfterWindow", Map.of(),
                (count, actors) -> new GroupedContent("Cửa sổ mới", "AfterWindow"));
        assertThat(afterExpiry.getId()).isNotEqualTo(freshAfterDelete.getId());
        assertThat(afterExpiry.getAggregatedCount()).isEqualTo(1);
        assertThat(repository.findById(freshAfterDelete.getId()).orElseThrow().getActiveGroup()).isNull();
        assertThat(notifications.getUserNotifications(List.of("u-author"))).hasSize(2);
    }

    @Test
    void paginatedInboxSupportsLegacyDocsCategoriesStatusOrganizerAndLiteralSearch() {
        Instant now = Instant.now();
        // Bản ghi cũ chưa có trường inboxCategory
        repository.insert(Notification.builder().id("leg-event").userId("u-1").type("TICKETS_ISSUED")
                .title("Vé [Concert] đã sẵn sàng").message("Đơn hàng #1").readStatus(null).createdAt(now.minusSeconds(50)).build());
        repository.insert(Notification.builder().id("leg-fin").userId("u-1").type("PAYOUT_APPROVED")
                .title("Chi trả thành công").message("Đã chuyển khoản").readStatus(true).createdAt(now.minusSeconds(40)).build());
        repository.insert(Notification.builder().id("leg-blog").userId("u-1").type("BLOG_APPROVED")
                .title("Bài viết được duyệt").message("Hậu trường").organizerId("org-1").organizerName("Halo Studio")
                .readStatus(false).createdAt(now.minusSeconds(30)).build());
        repository.insert(Notification.builder().id("leg-inter").userId("u-1").type("REVIEW_CREATED")
                .title("Có đánh giá mới").message("5 sao").organizerId("org-1").organizerName("Halo Studio")
                .readStatus(false).createdAt(now.minusSeconds(20)).build());
        repository.insert(Notification.builder().id("leg-sys").userId("u-1").type(null)
                .title("Bảo trì hệ thống").message("Thông báo").readStatus(true).createdAt(now.minusSeconds(10)).build());
        // Mục đã xóa và mục nội bộ nhân sự không được tính vào kênh PUBLIC
        repository.insert(Notification.builder().id("deleted-item").userId("u-1").type("BLOG_APPROVED")
                .readStatus(false).createdAt(now).deletedAt(now).build());
        repository.insert(Notification.builder().id("staff-item").userId("u-1").type("ORGANIZER_ANNOUNCEMENT")
                .visibility(NotificationVisibility.STAFF).readStatus(false).createdAt(now).build());

        var fullPage = notifications.getUserNotificationsPage(
                List.of("u-1"), InboxChannel.PUBLIC, "ALL", null, null, null, 0, 2);
        assertThat(fullPage.total()).isEqualTo(5);
        assertThat(fullPage.totalPages()).isEqualTo(3);
        assertThat(fullPage.unreadCount()).isEqualTo(3); // leg-event (null), leg-blog (false), leg-inter (false) — 3 mục chưa đọc
        assertThat(fullPage.items()).extracting(NotificationResponse -> NotificationResponse.getId())
                .containsExactly("leg-sys", "leg-inter");
        assertThat(fullPage.countsByCategory()).containsEntry(InboxCategory.EVENT, 1L)
                .containsEntry(InboxCategory.FINANCE, 1L)
                .containsEntry(InboxCategory.BLOG, 1L)
                .containsEntry(InboxCategory.INTERACTION, 1L)
                .containsEntry(InboxCategory.SYSTEM, 1L);

        assertThat(notifications.getUnreadCount(List.of("u-1"), InboxChannel.PUBLIC).unreadCount()).isEqualTo(3);

        // Lọc theo category=EVENT (gồm cả bản ghi cũ có inboxCategory == null)
        var eventPage = notifications.getUserNotificationsPage(
                List.of("u-1"), InboxChannel.PUBLIC, "ALL", InboxCategory.EVENT, null, null, 0, 20);
        assertThat(eventPage.items()).extracting(n -> n.getId()).containsExactly("leg-event");
        assertThat(eventPage.items().getFirst().getInboxCategory()).isEqualTo(InboxCategory.EVENT);

        // Lọc theo status=UNREAD + organizerId=org-1
        var orgUnread = notifications.getUserNotificationsPage(
                List.of("u-1"), InboxChannel.PUBLIC, "UNREAD", null, "org-1", null, 0, 20);
        assertThat(orgUnread.items()).extracting(n -> n.getId()).containsExactly("leg-inter", "leg-blog");

        // Tìm kiếm theo chuỗi nguyên văn: "[Concert]" khớp, còn ".*" không khớp
        var literalHit = notifications.getUserNotificationsPage(
                List.of("u-1"), InboxChannel.PUBLIC, "ALL", null, null, "[Concert]", 0, 20);
        assertThat(literalHit.items()).extracting(n -> n.getId()).containsExactly("leg-event");
        var regexMiss = notifications.getUserNotificationsPage(
                List.of("u-1"), InboxChannel.PUBLIC, "ALL", null, null, ".*", 0, 20);
        assertThat(regexMiss.total()).isZero();
    }

    @Test
    void highRiskRedeliveryCreatesOneAdminNotificationPerRevision() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        BlogNotificationListener listener = new BlogNotificationListener(mapper, notifications);
        when(directory.canonicalIdOrAlias("ADMIN")).thenReturn("ADMIN");
        String first = """
                {"eventId":"blog:RISK_HIGH:rev-1","eventType":"BLOG_RISK_HIGH","recipientUserId":"ADMIN",
                "postId":"post-1","revisionId":"rev-1","versionNumber":1,"postTitle":"Bài viết cần kiểm duyệt",
                "requestType":"NEW_POST","deepLink":"/admin/blog/moderation/rev-1"}
                """;
        String second = """
                {"eventId":"blog:RISK_HIGH:rev-2","eventType":"BLOG_RISK_HIGH","recipientUserId":"ADMIN",
                "postId":"post-1","revisionId":"rev-2","versionNumber":2,"postTitle":"Bài viết cần kiểm duyệt",
                "requestType":"EDIT","deepLink":"/admin/blog/moderation/rev-2"}
                """;

        listener.onBlogNotification(new ConsumerRecord<>("blog", 0, 1L, "post-1", first));
        listener.onBlogNotification(new ConsumerRecord<>("blog", 0, 2L, "post-1", second));
        listener.onBlogNotification(new ConsumerRecord<>("blog", 0, 3L, "post-1", first));

        var adminPage = notifications.getUserNotificationsPage(
                List.of("admin-1", "ADMIN"), InboxChannel.PUBLIC, "ALL", InboxCategory.BLOG, null, null, 0, 20);
        assertThat(adminPage.items()).extracting(n -> mapper.readTree(n.getVariablesJson()).path("deepLink").asText())
                .containsExactlyInAnyOrder("/admin/blog/moderation/rev-1", "/admin/blog/moderation/rev-2");
        assertThat(notifications.getUserNotifications(List.of("org-1", "customer-1"), InboxChannel.ALL)).isEmpty();
        verify(stomp, times(2)).convertAndSend(eq("/topic/admin-notifications"), any(Object.class));
        verifyNoMoreInteractions(stomp);
    }

    @Test
    void organizerOperationalItemsStayStaffScopedAndAdminsKeepIndependentReadUnreadDeleteState() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        BlogNotificationListener blogListener = new BlogNotificationListener(mapper, notifications);
        InteractionNotificationListener interactionListener = new InteractionNotificationListener(mapper, notifications);
        when(directory.canonicalIdOrAlias(anyString())).thenAnswer(inv -> inv.getArgument(0));

        // 1. Thông báo vận hành STAFF của Ban tổ chức (trực tiếp & gộp nhóm)
        blogListener.onBlogNotification(new ConsumerRecord<>("blog", 0, 1L, "p-1", """
                {"eventId":"blog:APPROVED:rev-1","eventType":"BLOG_APPROVED","recipientUserId":"org-owner",
                "postId":"p-1","revisionId":"rev-1","postTitle":"Bài viết sự kiện","organizerId":"org-1"}
                """));
        interactionListener.onInteractionNotification(new ConsumerRecord<>("interaction", 0, 2L, "rev-1", """
                {"notificationEventId":"REVIEW_CREATED:rev-1","eventType":"REVIEW_CREATED",
                "recipientUserId":"org-owner","eventId":"ev-1","eventTitle":"Live Show","reviewId":"rev-1",
                "organizerId":"org-1","organizerName":"Halo Live","actorName":"Minh","rating":5}
                """));
        interactionListener.onInteractionNotification(new ConsumerRecord<>("interaction", 0, 3L, "c-org", """
                {"notificationEventId":"BLOG_COMMENT_CREATED:c-org","eventType":"BLOG_COMMENT_CREATED",
                "recipientUserId":"org-owner","postId":"p-1","postTitle":"Bài viết sự kiện",
                "organizerId":"org-1","organizerName":"Halo Live","commentId":"c-org","actorName":"Lan"}
                """));
        interactionListener.onInteractionNotification(new ConsumerRecord<>("interaction", 0, 4L, "q-hidden", """
                {"notificationEventId":"COMMENT_HIDDEN:q-hidden","eventType":"COMMENT_HIDDEN",
                "recipientUserId":"org-owner","eventId":"ev-1","eventTitle":"Live Show",
                "commentId":"q-hidden","authorType":"ORGANIZER","reason":"Vi phạm"}
                """));

        // 2. Thông báo PUBLIC cho khách/người theo dõi của cùng người dùng (kiêm vai trò BTC + khách)
        interactionListener.onInteractionNotification(new ConsumerRecord<>("interaction", 0, 5L, "follow-1", """
                {"notificationEventId":"FOLLOWED_POST_PUBLISHED:follow-1","eventType":"FOLLOWED_POST_PUBLISHED",
                "recipientUserId":"org-owner","organizerId":"org-2","organizerName":"Other Org",
                "postId":"p-2","postTitle":"Tin tức mới"}
                """));
        interactionListener.onInteractionNotification(new ConsumerRecord<>("interaction", 0, 6L, "c-cust", """
                {"notificationEventId":"BLOG_COMMENT_CREATED:c-cust","eventType":"BLOG_COMMENT_CREATED",
                "recipientUserId":"org-owner","postId":"p-user","postTitle":"Blog cá nhân",
                "commentId":"c-cust","actorName":"Vy"}
                """));

        var publicPage = notifications.getUserNotificationsPage(
                List.of("org-owner"), InboxChannel.PUBLIC, "ALL", null, null, null, 0, 20);
        assertThat(publicPage.total()).isEqualTo(2);
        assertThat(publicPage.unreadCount()).isEqualTo(2);
        assertThat(publicPage.items()).extracting(n -> n.getType())
                .containsExactlyInAnyOrder("FOLLOWED_POST_PUBLISHED", "BLOG_COMMENT_CREATED");
        assertThat(publicPage.items()).allSatisfy(n -> assertThat(n.getVisibility()).isEqualTo(NotificationVisibility.PUBLIC));

        var staffPage = notifications.getUserNotificationsPage(
                List.of("org-owner"), InboxChannel.STAFF, "ALL", null, null, null, 0, 20);
        assertThat(staffPage.total()).isEqualTo(4);
        assertThat(staffPage.unreadCount()).isEqualTo(4);
        assertThat(staffPage.items()).extracting(n -> n.getType())
                .containsExactlyInAnyOrder("BLOG_APPROVED", "REVIEW_CREATED", "BLOG_COMMENT_CREATED", "COMMENT_HIDDEN");
        assertThat(staffPage.items()).allSatisfy(n -> {
            assertThat(n.getVisibility()).isEqualTo(NotificationVisibility.STAFF);
            assertThat(n.getSource()).isEqualTo(NotificationSource.ORGANIZER);
        });

        var allPage = notifications.getUserNotificationsPage(
                List.of("org-owner"), InboxChannel.ALL, "ALL", null, null, null, 0, 20);
        assertThat(allPage.total()).isEqualTo(6);
        assertThat(notifications.getUnreadCount(List.of("org-owner"), InboxChannel.PUBLIC).unreadCount()).isEqualTo(2);
        assertThat(notifications.getUnreadCount(List.of("org-owner"), InboxChannel.STAFF).unreadCount()).isEqualTo(4);

        verify(stomp, times(4)).convertAndSend(eq("/topic/staff-notifications/org-owner"), any(Object.class));
        verify(stomp, times(2)).convertAndSend(eq("/topic/user-notifications/org-owner"), any(Object.class));

        // 3. Thông báo kiểm duyệt riêng từng admin + dự phòng ADMIN cũ + trạng thái đọc/xóa độc lập
        blogListener.onBlogNotification(new ConsumerRecord<>("blog", 0, 7L, "sub-1", """
                {"eventId":"blog:SUBMITTED:rev-9:admin-1","eventType":"BLOG_SUBMITTED","recipientUserId":"admin-1",
                "postId":"p-9","revisionId":"rev-9","postTitle":"Bài chờ duyệt"}
                """));
        blogListener.onBlogNotification(new ConsumerRecord<>("blog", 0, 8L, "sub-2", """
                {"eventId":"blog:SUBMITTED:rev-9:admin-2","eventType":"BLOG_SUBMITTED","recipientUserId":"admin-2",
                "postId":"p-9","revisionId":"rev-9","postTitle":"Bài chờ duyệt"}
                """));
        interactionListener.onInteractionNotification(new ConsumerRecord<>("interaction", 0, 9L, "rep-1", """
                {"notificationEventId":"INTERACTION_REPORT_CREATED:rep-1:ADMIN","eventType":"INTERACTION_REPORT_CREATED",
                "recipientUserId":"ADMIN","reportId":"rep-1","targetType":"REVIEW","targetId":"rev-1","reason":"SPAM"}
                """));

        verify(stomp).convertAndSend(eq("/topic/user-notifications/admin-1"), any(Object.class));
        verify(stomp).convertAndSend(eq("/topic/user-notifications/admin-2"), any(Object.class));
        verify(stomp).convertAndSend(eq("/topic/admin-notifications"), any(Object.class));

        var admin1Unified = notifications.getUserNotificationsPage(
                List.of("admin-1", "ADMIN"), InboxChannel.PUBLIC, "ALL", null, null, null, 0, 20);
        assertThat(admin1Unified.total()).isEqualTo(2);
        assertThat(admin1Unified.unreadCount()).isEqualTo(2);
        String admin1ItemId = admin1Unified.items().stream()
                .filter(n -> "admin-1".equals(n.getUserId())).findFirst().orElseThrow().getId();
        String admin2ItemId = notifications.getUserNotifications(List.of("admin-2"), InboxChannel.PUBLIC).getFirst().getId();

        // admin-1 đánh dấu đã đọc, chưa đọc rồi xóa mục kiểm duyệt cá nhân -> admin-2 vẫn chưa đọc và còn nguyên
        assertThat(notifications.markAsRead(admin1ItemId, List.of("admin-1")).getReadStatus()).isTrue();
        assertThat(notifications.getUnreadCount(List.of("admin-1", "ADMIN"), InboxChannel.PUBLIC).unreadCount()).isEqualTo(1);
        assertThat(notifications.getUnreadCount(List.of("admin-2", "ADMIN"), InboxChannel.PUBLIC).unreadCount()).isEqualTo(2);

        assertThat(notifications.markAsUnread(admin1ItemId, List.of("admin-1")).getReadStatus()).isFalse();
        assertThat(notifications.getUnreadCount(List.of("admin-1", "ADMIN"), InboxChannel.PUBLIC).unreadCount()).isEqualTo(2);

        notifications.delete(admin1ItemId, List.of("admin-1"));
        assertThat(notifications.getUserNotifications(List.of("admin-1"), InboxChannel.PUBLIC)).isEmpty();
        assertThat(notifications.getUserNotifications(List.of("admin-2"), InboxChannel.PUBLIC))
                .extracting(n -> n.getId()).containsExactly(admin2ItemId);
        assertThat(notifications.getUnreadCount(List.of("admin-1", "ADMIN"), InboxChannel.PUBLIC).unreadCount()).isEqualTo(1);
    }

    private void insert(String id, String userId, Instant createdAt, Instant deletedAt) {
        repository.insert(Notification.builder().id(id).userId(userId).createdAt(createdAt).deletedAt(deletedAt).build());
    }

    private static Query id(String id) {
        return Query.query(Criteria.where("id").is(id));
    }

    private static AnnouncementRequest request(Audience audience) {
        return new AnnouncementRequest(UUID.randomUUID().toString(), " Title ", " Message ", NotificationPriority.URGENT, audience);
    }
}
