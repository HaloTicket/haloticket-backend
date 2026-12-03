package com.haloticket.notification_service.service;

import com.haloticket.notification_service.client.AnnouncementDirectoryClient.RecipientContact;
import com.haloticket.notification_service.client.RecipientDirectory;
import com.haloticket.notification_service.entity.AdminAnnouncement;
import com.haloticket.notification_service.dto.request.AnnouncementRequest.Kind;
import com.haloticket.notification_service.entity.AnnouncementRecipient;
import com.haloticket.notification_service.event.NotificationEmailSender;
import com.haloticket.notification_service.repository.AnnouncementStore;
import com.haloticket.notification_service.service.impl.NotificationServiceImpl;
import feign.FeignException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.time.Instant;

@Component
@ConditionalOnProperty(name = "notification.announcements.enabled", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class AdminAnnouncementWorker {
    private static final int PAGE_SIZE = 200;
    private static final int DELIVERY_BATCH_SIZE = 50;
    private static final int MAX_ATTEMPTS = 5;

    private final AnnouncementStore store;
    private final RecipientDirectory directory;
    private final NotificationServiceImpl notifications;
    private final OrganizerRecipients organizerRecipients;
    private final NotificationEmailSender emailSender;

    @Scheduled(fixedDelayString = "${notification.announcements.poll-interval-ms:1000}")
    public void runNext() {
        var job = store.claim();
        if (job == null) return;
        Kind kind = job.getPayload().audience().kind();
        boolean organizer = job.getOrganizerEventId() != null;
        if ((kind == Kind.EVENT_BUYERS || kind == Kind.EVENT_STAFF) != organizer
                || (organizer && (job.getEventTitle() == null || job.getCategory() == null
                        || (kind == Kind.EVENT_STAFF) != job.effectiveTarget().staff()))) {
            store.fail(job, "INVALID_ORGANIZER_ANNOUNCEMENT");
            return;
        }
        if (job.getAttempts() > MAX_ATTEMPTS) {
            store.fail(job, "DELIVERY_RETRY_EXHAUSTED");
            return;
        }

        try {
            if (job.getSnapshotId() == null) {
                freezeRecipients(job);
            }
            deliverInbox(job);
        } catch (LeaseExpired ignored) {
            log.debug("Announcement lease expired for {}", job.getId());
        } catch (IneligibleAudience exception) {
            store.fail(job, exception.code);
        } catch (FeignException.NotFound exception) {
            store.fail(job, "RECIPIENT_NOT_FOUND");
        } catch (FeignException.Forbidden exception) {
            store.fail(job, "RECIPIENT_SCOPE_FORBIDDEN");
        } catch (RuntimeException exception) {
            log.warn("Announcement {} failed on attempt {}", job.getId(), job.getAttempts(), exception);
            if (job.getAttempts() < MAX_ATTEMPTS) {
                store.retry(job);
            } else {
                store.fail(job, "DELIVERY_RETRY_EXHAUSTED");
            }
        }
    }

    @Scheduled(fixedDelayString = "${notification.announcements.poll-interval-ms:1000}")
    public void runNextEmail() {
        var job = store.claimEmail();
        if (job == null) return;
        if (job.getAttempts() > MAX_ATTEMPTS) {
            store.fail(job, "EMAIL_DELIVERY_RETRY_EXHAUSTED");
            return;
        }
        try {
            deliverEmails(job);
        } catch (LeaseExpired ignored) {
            log.debug("Announcement email lease expired for {}", job.getId());
        } catch (RuntimeException exception) {
            log.warn("Announcement {} email processing failed on attempt {}", job.getId(), job.getAttempts(), exception);
            if (job.getAttempts() < MAX_ATTEMPTS) {
                store.retry(job);
            } else {
                store.fail(job, "EMAIL_DELIVERY_RETRY_EXHAUSTED");
            }
        }
    }

    private void freezeRecipients(AdminAnnouncement job) {
        if (job.getOrganizerEventId() != null) {
            organizerRecipients.forEachBatch(job.getOrganizerEventId(), job.effectiveDeliveryActorId(),
                    job.effectiveTarget(), () -> requireLease(store.renew(job)), ids -> {
                        requireLease(store.renew(job));
                        store.addRecipients(job, ids);
                    });
            long count = store.countStagedRecipients(job);
            if (job.isRecipientCountConfirmed() && !Long.valueOf(count).equals(job.getPreviewRecipientCount())) {
                throw new IneligibleAudience("RECIPIENT_COUNT_CHANGED");
            }
            if (count == 0) throw new IneligibleAudience("NO_ELIGIBLE_RECIPIENTS");
            sealSnapshot(job, count);
            return;
        }
        var audience = job.getPayload().audience();
        Instant cutoff = job.getCreatedAt();
        String cursor = "";
        while (true) {
            requireLease(store.renew(job));
            List<String> page = switch (audience.kind()) {
                case ALL -> directory.activeAccounts(cutoff, cursor, PAGE_SIZE);
                case USER -> List.of(directory.activeAccount(audience.userId(), cutoff));
                case EVENT_ORGANIZING_TEAM -> directory.eventTeam(audience.eventId(), cutoff, cursor, PAGE_SIZE);
                case EVENT_BUYERS, EVENT_STAFF -> throw new IllegalStateException("An organizer event is required");
            };

            List<String> eligible = switch (audience.kind()) {
                case ALL, USER -> page;
                case EVENT_ORGANIZING_TEAM -> directory.activeMatches(cutoff, page);
                case EVENT_BUYERS, EVENT_STAFF -> throw new IllegalStateException("An organizer event is required");
            };
            requireLease(store.renew(job));
            store.addRecipients(job, eligible);
            if (page.size() < PAGE_SIZE) break;
            String next = page.getLast();
            if (cursor.equals(next)) throw new IllegalStateException("Recipient cursor did not advance");
            cursor = next;
        }

        long count = store.countStagedRecipients(job);
        if (count == 0 && (audience.kind() == Kind.USER || audience.kind() == Kind.EVENT_ORGANIZING_TEAM)) {
            throw new IneligibleAudience("NO_ELIGIBLE_RECIPIENTS");
        }
        sealSnapshot(job, count);
    }

    private void sealSnapshot(AdminAnnouncement job, long count) {
        // Token chỉ xác định snapshot hoàn chỉnh sau khi thao tác compare-and-set này thành công.
        requireLease(store.sealSnapshot(job, count));
        job.setSnapshotId(job.getLeaseToken());
        store.discardOldSnapshots(job);
    }

    private void deliverInbox(AdminAnnouncement job) {
        var payload = job.getPayload();
        boolean sendEmail = job.getOrganizerEventId() == null && payload.emailEnabled();
        while (true) {
            requireLease(store.renew(job));
            var batch = store.pendingRecipients(job, job.getSnapshotId(), DELIVERY_BATCH_SIZE);
            if (batch.isEmpty()) {
                if (sendEmail) store.queueEmail(job);
                else store.complete(job);
                return;
            }
            for (var recipient : batch) {
                if (job.getOrganizerEventId() != null) {
                    notifications.deliverOrganizerAnnouncement(job, recipient.userId());
                } else {
                    notifications.deliverAnnouncement(job.getId(), recipient.userId(), payload.title(), payload.message(),
                            payload.priority());
                }
                store.markDelivered(recipient);
            }
        }
    }

    private void deliverEmails(AdminAnnouncement job) {
        while (true) {
            requireLease(store.renew(job));
            var batch = store.pendingEmailRecipients(job, DELIVERY_BATCH_SIZE);
            if (batch.isEmpty()) {
                store.complete(job);
                return;
            }
            var contacts = directory.recipientContacts(batch.stream().map(AnnouncementRecipient::userId).toList());
            for (var recipient : batch) {
                requireLease(store.renew(job));
                deliverAnnouncementEmail(job, recipient, contacts.get(recipient.userId()));
            }
        }
    }

    /** Gửi email thông báo cho một người nhận; lỗi gửi từng thư được ghi nhận riêng để không chặn cả đợt gửi. */
    private void deliverAnnouncementEmail(AdminAnnouncement job, AnnouncementRecipient recipient, RecipientContact contact) {
        if (contact == null || contact.email() == null || contact.email().isBlank()) {
            log.warn("Missing recipient email for announcement {} user {}", job.getId(), recipient.userId());
            store.markEmailFailed(recipient);
            return;
        }
        try {
            var payload = job.getPayload();
            emailSender.sendAdminAnnouncement(contact.email(), contact.fullName(), payload.title(), payload.message(),
                    payload.priority());
        } catch (RuntimeException exception) {
            log.warn("Admin announcement {} email delivery failed for user {} ({})",
                    job.getId(), recipient.userId(), exception.getClass().getSimpleName());
            store.markEmailFailed(recipient);
            return;
        }
        store.markEmailSent(recipient);
    }

    private static void requireLease(boolean valid) {
        if (!valid) throw new LeaseExpired();
    }

    private static class LeaseExpired extends RuntimeException {}

    private static class IneligibleAudience extends RuntimeException {
        private final String code;

        private IneligibleAudience(String code) {
            this.code = code;
        }
    }
}
