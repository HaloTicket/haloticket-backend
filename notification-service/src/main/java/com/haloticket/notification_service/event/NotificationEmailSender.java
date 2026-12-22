package com.haloticket.notification_service.event;

import com.haloticket.notification_service.entity.NotificationTemplate;
import com.haloticket.notification_service.enums.NotificationPriority;
import com.haloticket.notification_service.exception.NotificationErrorCode;
import com.haloticket.notification_service.exception.NotificationException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSender;
import com.haloticket.notification_service.enums.NotificationType;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;
import java.util.Map;

/** Gửi email thông báo: chọn tệp HTML theo loại mẫu, dựng nội dung rồi gửi qua {@code JavaMailSender}. */
@Service
public class NotificationEmailSender {
    private final JavaMailSender mailSender;
    private final String from;
    private final EmailTemplateRenderer renderer;
    private final String frontendBaseUrl;

    /**
     * Khởi tạo bộ gửi email (giữ tương thích cho các bài test không truyền địa chỉ frontend).
     *
     * @param mailSender bộ gửi thư của Spring
     * @param from địa chỉ người gửi, cấu hình {@code notification.mail.from}
     * @param renderer bộ dựng HTML từ tệp mẫu
     */
    public NotificationEmailSender(JavaMailSender mailSender,
            String from,
            EmailTemplateRenderer renderer) {
        this(mailSender, from, renderer, "http://localhost:5173");
    }

    /**
     * Khởi tạo bộ gửi email với đầy đủ cấu hình địa chỉ gửi và đường dẫn frontend.
     *
     * @param mailSender bộ gửi thư của Spring
     * @param from địa chỉ người gửi, cấu hình {@code notification.mail.from}
     * @param renderer bộ dựng HTML từ tệp mẫu
     * @param frontendBaseUrl đường dẫn gốc của ứng dụng web, cấu hình {@code notification.frontend-base-url}
     */
    @Autowired
    public NotificationEmailSender(JavaMailSender mailSender,
            @Value("${notification.mail.from:no-reply@haloticket.local}") String from,
            EmailTemplateRenderer renderer,
            @Value("${notification.frontend-base-url:http://localhost:5173}") String frontendBaseUrl) {
        this.mailSender = mailSender;
        this.from = from;
        this.renderer = renderer;
        this.frontendBaseUrl = frontendBaseUrl == null || frontendBaseUrl.isBlank()
                ? "http://localhost:5173"
                : frontendBaseUrl.replaceAll("/+$", "");
    }

    /**
     * Gửi email thông báo từ quản trị viên tới một người nhận bằng mẫu {@code admin-announcement.html}.
     *
     * @param recipient email người nhận
     * @param fullName tên hiển thị của người nhận (để trống sẽ dùng "Quý khách")
     * @param title tiêu đề thông báo
     * @param body nội dung thông báo
     * @param priority mức độ ưu tiên thông báo
     * @throws NotificationException {@code RECIPIENT_EMAIL_REQUIRED} (400) khi thiếu email;
     * {@code EMAIL_DELIVERY_FAILED} (503) khi gửi thư lỗi
     */
    public void sendAdminAnnouncement(String recipient, String fullName, String title, String body,
                                      NotificationPriority priority) {
        sendNotice(recipient, fullName, title, body, priority, "/notifications");
    }

    public void sendPayoutConfirmation(String recipient, String fullName, String title, String body, String payoutId) {
        sendNotice(recipient, fullName, title, body, NotificationPriority.NORMAL,
                "/organizer/finance/withdrawals/" + payoutId);
    }

    private void sendNotice(String recipient, String fullName, String title, String body,
                            NotificationPriority priority, String path) {
        if (recipient == null || recipient.isBlank()) {
            throw new NotificationException(NotificationErrorCode.RECIPIENT_EMAIL_REQUIRED,
                    "Notification recipient email is required", 400);
        }
        NotificationPriority effectivePriority = priority == null ? NotificationPriority.NORMAL : priority;
        String safeName = fullName == null || fullName.isBlank() ? "Quý khách" : fullName.strip();
        String subjectPrefix = switch (effectivePriority) {
            case URGENT -> "[Khẩn cấp] ";
            case IMPORTANT -> "[Quan trọng] ";
            case NORMAL -> "";
        };
        String priorityLabel = switch (effectivePriority) {
            case URGENT -> "Thông báo khẩn cấp";
            case IMPORTANT -> "Thông báo quan trọng";
            case NORMAL -> "Thông báo từ HaloTicket";
        };
        Map<String, String> variables = Map.of(
                "fullName", safeName,
                "priorityLabel", priorityLabel,
                "title", title == null ? "" : title,
                "message", body == null ? "" : body,
                "notificationsUrl", frontendBaseUrl + path
        );
        MimeMessage message = mailSender.createMimeMessage();
        try {
            MimeMessageHelper helper = new MimeMessageHelper(message, false, "UTF-8");
            helper.setFrom(from);
            helper.setTo(recipient.strip());
            helper.setSubject(subjectPrefix + (title == null ? "Thông báo" : title) + " - HaloTicket");
            helper.setText(renderer.render("admin-announcement.html", variables), true);
            mailSender.send(message);
        } catch (MessagingException | RuntimeException exception) {
            if (exception instanceof NotificationException notificationException)
                throw notificationException;
            throw new NotificationException(NotificationErrorCode.EMAIL_DELIVERY_FAILED,
                    "Email delivery failed", 503, exception);
        }
    }

    /**
     * Gửi email HTML tới người nhận: tiêu đề lấy từ mẫu đã thay biến, thân dựng từ tệp HTML tương ứng loại mẫu.
     *
     * @param template mẫu thông báo (loại và mẫu tiêu đề)
     * @param recipient email người nhận
     * @param variables biến thay thế
     * @throws NotificationException {@code RECIPIENT_EMAIL_REQUIRED} (400) khi thiếu email;
     * {@code EMAIL_DELIVERY_FAILED} (503) khi gửi thư lỗi
     */
    public void send(NotificationTemplate template, String recipient, Map<String, String> variables) {
        if (recipient == null || recipient.isBlank()) {
            throw new NotificationException(NotificationErrorCode.RECIPIENT_EMAIL_REQUIRED,
                    "Notification recipient email is required", 400);
        }
        MimeMessage message = mailSender.createMimeMessage();
        try {
            MimeMessageHelper helper = new MimeMessageHelper(message, false, "UTF-8");
            helper.setFrom(from);
            helper.setTo(recipient);
            helper.setSubject(render(template.getSubjectTemplate(), variables));
            helper.setText(renderer.render(fileFor(template.getType()), variables), true);
            mailSender.send(message);
        } catch (MessagingException | RuntimeException exception) {
            if (exception instanceof NotificationException notificationException)
                throw notificationException;
            throw new NotificationException(NotificationErrorCode.EMAIL_DELIVERY_FAILED,
                    "Email delivery failed", 503, exception);
        }
    }

    /**
     * Chọn tệp HTML theo loại thông báo: xác nhận vé, kết quả eKYC, còn lại dùng mẫu chào mừng.
     *
     * @param type loại thông báo
     * @return tên tệp mẫu trong {@code templates/}
     */
    private String fileFor(NotificationType type) {
        return switch (type) {
            case TICKET_CONFIRMATION -> "order-confirmation.html";
            case EKYC_RESULT -> "email-verification.html";
            default -> "welcome.html";
        };
    }

    /**
     * Thay {@code {{biến}}} trong chuỗi mẫu tiêu đề bằng giá trị tương ứng (không escape vì tiêu đề là văn bản thuần).
     *
     * @param template chuỗi mẫu, null được coi là rỗng
     * @param variables biến thay thế, có thể null
     * @return chuỗi đã thay biến
     */
    private String render(String template, Map<String, String> variables) {
        String rendered = template == null ? "" : template;
        if (variables != null)
            for (Map.Entry<String, String> entry : variables.entrySet()) {
                rendered = rendered.replace("{{" + entry.getKey() + "}}", entry.getValue());
            }
        return rendered;
    }
}
