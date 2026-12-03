package com.haloticket.notification_service.service;

import com.haloticket.notification_service.client.AnnouncementDirectoryClient.RecipientContact;
import com.haloticket.notification_service.client.RecipientDirectory;
import com.haloticket.notification_service.dto.request.AnnouncementRequest;
import com.haloticket.notification_service.dto.request.AnnouncementRequest.Audience;
import com.haloticket.notification_service.dto.request.AnnouncementRequest.Kind;
import com.haloticket.notification_service.entity.AdminAnnouncement;
import com.haloticket.notification_service.entity.AnnouncementRecipient;
import com.haloticket.notification_service.enums.NotificationPriority;
import com.haloticket.notification_service.event.EmailTemplateRenderer;
import com.haloticket.notification_service.event.NotificationEmailSender;
import com.haloticket.notification_service.repository.AnnouncementStore;
import com.haloticket.notification_service.service.impl.NotificationServiceImpl;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.springframework.mail.javamail.JavaMailSender;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Kiểm thử luồng gửi email kèm theo khi quản trị viên phát thông báo. */
class AdminAnnouncementEmailTest {

    @Test
    void sendAdminAnnouncementRendersEscapedHtmlAndPrioritySubject() throws Exception {
        JavaMailSender mailSender = mock(JavaMailSender.class);
        MimeMessage mimeMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(mailSender.createMimeMessage()).thenReturn(mimeMessage);

        var sender = new NotificationEmailSender(mailSender, "no-reply@haloticket.vn",
                new EmailTemplateRenderer(), "https://haloticket.vn/");

        sender.sendAdminAnnouncement("user@example.com", "Nguyễn <Admin>", "Bảo trì hệ thống",
                "Hệ thống tạm dừng <b>10 phút</b>\nXin cảm ơn.", NotificationPriority.URGENT);

        verify(mailSender).send(mimeMessage);
        assertThat(mimeMessage.getSubject()).isEqualTo("[Khẩn cấp] Bảo trì hệ thống - HaloTicket");
        String body = (String) mimeMessage.getContent();
        assertThat(body).contains("Nguyễn &lt;Admin&gt;");
        assertThat(body).contains("Thông báo khẩn cấp");
        assertThat(body).contains("Hệ thống tạm dừng &lt;b&gt;10 phút&lt;/b&gt;");
        assertThat(body).contains("https://haloticket.vn/notifications");
    }

    @Test
    void workerDeliversInAppAndEmailsBatchAndContinuesOnPerRecipientFailure() {
        AnnouncementStore store = mock(AnnouncementStore.class);
        RecipientDirectory directory = mock(RecipientDirectory.class);
        NotificationServiceImpl notifications = mock(NotificationServiceImpl.class);
        OrganizerRecipients organizerRecipients = mock(OrganizerRecipients.class);
        NotificationEmailSender emailSender = mock(NotificationEmailSender.class);

        var request = new AnnouncementRequest(UUID.randomUUID().toString(), "Cập nhật chính sách",
                "Nội dung cập nhật", NotificationPriority.IMPORTANT, new Audience(Kind.ALL, null, null), true);
        var job = AdminAnnouncement.builder()
                .id("ann-1")
                .actorId("admin-1")
                .requestId(request.requestId())
                .payload(request.validated())
                .status(AdminAnnouncement.Status.PROCESSING)
                .snapshotId("snap-1")
                .leaseToken("snap-1")
                .recipientCount(3)
                .attempts(1)
                .createdAt(Instant.now())
                .build();

        var r1 = new AnnouncementRecipient("snap-1:u1", "ann-1", "snap-1", "u1", null, null, null);
        var r2 = new AnnouncementRecipient("snap-1:u2", "ann-1", "snap-1", "u2", null, null, null);
        var r3 = new AnnouncementRecipient("snap-1:u3", "ann-1", "snap-1", "u3", null, null, null);

        when(store.claim()).thenReturn(job);
        when(store.renew(job)).thenReturn(true);
        when(store.pendingRecipients(eq(job), eq("snap-1"), anyInt())).thenReturn(List.of(r1, r2, r3), List.of());
        when(store.claimEmail()).thenReturn(job);
        when(store.pendingEmailRecipients(eq(job), anyInt())).thenReturn(List.of(r1, r2, r3), List.of());
        when(directory.recipientContacts(List.of("u1", "u2", "u3"))).thenReturn(Map.of(
                "u1", new RecipientContact("u1", "u1@example.com", "Người dùng 1"),
                "u2", new RecipientContact("u2", "u2@example.com", "Người dùng 2")
                // u3 thiếu thông tin email trong danh bạ
        ));
        doThrow(new RuntimeException("SMTP timeout"))
                .when(emailSender).sendAdminAnnouncement(eq("u2@example.com"), any(), any(), any(), any());

        var worker = new AdminAnnouncementWorker(store, directory, notifications, organizerRecipients, emailSender);
        worker.runNext();
        verifyNoInteractions(emailSender);
        verify(directory, never()).recipientContacts(any());
        verify(store).queueEmail(job);
        worker.runNextEmail();

        verify(notifications).deliverAnnouncement("ann-1", "u1", "Cập nhật chính sách", "Nội dung cập nhật", NotificationPriority.IMPORTANT);
        verify(notifications).deliverAnnouncement("ann-1", "u2", "Cập nhật chính sách", "Nội dung cập nhật", NotificationPriority.IMPORTANT);
        verify(notifications).deliverAnnouncement("ann-1", "u3", "Cập nhật chính sách", "Nội dung cập nhật", NotificationPriority.IMPORTANT);

        verify(emailSender).sendAdminAnnouncement("u1@example.com", "Người dùng 1", "Cập nhật chính sách", "Nội dung cập nhật", NotificationPriority.IMPORTANT);
        verify(emailSender).sendAdminAnnouncement("u2@example.com", "Người dùng 2", "Cập nhật chính sách", "Nội dung cập nhật", NotificationPriority.IMPORTANT);

        verify(store).markEmailSent(r1);
        verify(store).markEmailFailed(r2);
        verify(store).markEmailFailed(r3);
        verify(store).markDelivered(r1);
        verify(store).markDelivered(r2);
        verify(store).markDelivered(r3);
        verify(store).complete(job);
    }

    @Test
    void workerSkipsEmailLookupWhenSendEmailIsDisabled() {
        AnnouncementStore store = mock(AnnouncementStore.class);
        RecipientDirectory directory = mock(RecipientDirectory.class);
        NotificationServiceImpl notifications = mock(NotificationServiceImpl.class);
        OrganizerRecipients organizerRecipients = mock(OrganizerRecipients.class);
        NotificationEmailSender emailSender = mock(NotificationEmailSender.class);

        var request = new AnnouncementRequest(UUID.randomUUID().toString(), "Thông báo nội bộ",
                "Chỉ gửi trong ứng dụng", NotificationPriority.NORMAL, new Audience(Kind.ALL, null, null), false);
        var job = AdminAnnouncement.builder()
                .id("ann-2")
                .actorId("admin-1")
                .requestId(request.requestId())
                .payload(request.validated())
                .status(AdminAnnouncement.Status.PROCESSING)
                .snapshotId("snap-2")
                .leaseToken("snap-2")
                .recipientCount(1)
                .attempts(1)
                .createdAt(Instant.now())
                .build();

        var r1 = new AnnouncementRecipient("snap-2:u1", "ann-2", "snap-2", "u1", null, null, null);
        when(store.claim()).thenReturn(job);
        when(store.renew(job)).thenReturn(true);
        when(store.pendingRecipients(eq(job), eq("snap-2"), anyInt())).thenReturn(List.of(r1), List.of());

        var worker = new AdminAnnouncementWorker(store, directory, notifications, organizerRecipients, emailSender);
        worker.runNext();

        verify(notifications).deliverAnnouncement("ann-2", "u1", "Thông báo nội bộ", "Chỉ gửi trong ứng dụng", NotificationPriority.NORMAL);
        verifyNoInteractions(emailSender);
        verify(directory, never()).recipientContacts(any());
        verify(store).markDelivered(r1);
        verify(store).complete(job);
    }

    @Test
    void serviceIncludesEmailCountsWhenSendEmailIsEnabled() {
        AnnouncementStore store = mock(AnnouncementStore.class);
        var service = new AdminAnnouncementService(store);
        var request = new AnnouncementRequest(UUID.randomUUID().toString(), "Tiêu đề", "Nội dung",
                NotificationPriority.NORMAL, new Audience(Kind.ALL, null, null), true).validated();
        var job = AdminAnnouncement.builder()
                .id("ann-3")
                .actorId("admin-1")
                .requestId(request.requestId())
                .payload(request)
                .status(AdminAnnouncement.Status.COMPLETED)
                .snapshotId("snap-3")
                .recipientCount(5)
                .build();

        when(store.findById("ann-3")).thenReturn(job);
        when(store.countStoredNotifications("ann-3")).thenReturn(5L);
        when(store.countEmailStatus("ann-3", "snap-3", AnnouncementRecipient.EMAIL_SENT)).thenReturn(4L);
        when(store.countEmailStatus("ann-3", "snap-3", AnnouncementRecipient.EMAIL_FAILED)).thenReturn(1L);

        var response = service.get("ann-3");
        assertThat(response.sendEmail()).isTrue();
        assertThat(response.emailDeliveredCount()).isEqualTo(4L);
        assertThat(response.emailFailedCount()).isEqualTo(1L);
    }
}
