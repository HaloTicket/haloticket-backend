package com.haloticket.event_service.member.service;

import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.member.config.MemberInvitationProperties;
import com.haloticket.event_service.member.dto.EventMemberInviteRequest;
import com.haloticket.event_service.member.dto.EventMemberResponse;
import com.haloticket.event_service.member.dto.MemberInvitationAcceptResponse;
import com.haloticket.event_service.member.dto.MemberInvitationPreviewResponse;
import com.haloticket.event_service.member.entity.StaffAssignment;
import com.haloticket.event_service.member.exception.RateLimitedException;
import com.haloticket.event_service.member.model.StaffAssignmentStatus;
import com.haloticket.event_service.member.model.StaffRole;
import com.haloticket.event_service.member.repository.StaffAssignmentRepository;
import com.haloticket.event_service.shared.client.InternalUserResponse;
import com.haloticket.event_service.shared.client.UserInternalServiceClient;
import com.haloticket.event_service.shared.client.UserInviteResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Xử lý quy trình mời thành viên, gửi lại lời mời và trả lời lời mời (xem trước, chấp nhận, từ chối). */
@Slf4j
@Component
@RequiredArgsConstructor
class MemberInvitationService {

    private final StaffAssignmentRepository staffAssignmentRepository;
    private final EventRepository eventRepository;
    private final UserInternalServiceClient userInternalServiceClient;
    private final KafkaTemplate<String, Object> kafkaTemplate;
    private final MemberInvitationProperties invitations;
    private final MemberAccessSupport accessSupport;

    /**
     * Mời một người vào sự kiện qua email. Chỉ OWNER hoặc ADMIN được mời; ADMIN không được gán OWNER và không ai được mời làm OWNER. Từ chối mời chính mình, người đã là thành viên hoặc còn lời mời đang chờ, và vượt giới hạn số lời mời mỗi ngày. Sinh token dùng một lần (chỉ lưu mã băm), lưu phân công ở trạng thái {@code PENDING} rồi phát thông báo email lời mời.
     * @param eventId id sự kiện
     * @param request email và vai trò được mời
     * @param authorization header Authorization của người mời
     * @return thông tin thành viên vừa được mời
     * @throws ResponseStatusException 400 khi email hoặc vai trò sai, 403 khi thiếu quyền, 404 khi không có sự kiện, 409 {@code ALREADY_MEMBER} hoặc {@code INVITATION_PENDING}, 422 {@code CANNOT_INVITE_OWNER}
     * @throws RateLimitedException khi vượt giới hạn lời mời trong 24 giờ
     */
    EventMemberResponse inviteMember(String eventId, EventMemberInviteRequest request, String authorization) {
        String uid = accessSupport.userIdFromAuth(authorization);
        StaffRole currentRole = accessSupport.requireRole(eventId, uid, StaffRole.OWNER, StaffRole.ADMIN);

        if (request == null || request.getRole() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_ROLE");
        }
        if (currentRole == StaffRole.ADMIN && request.getRole() == StaffRole.OWNER) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "ADMIN_CANNOT_ASSIGN_OWNER");
        }
        // lời mời không bao giờ tạo ra chủ sự kiện: quyền chủ chỉ đổi qua transfer-owner
        if (request.getRole() == StaffRole.OWNER) {
            throw new ResponseStatusException(HttpStatusCode.valueOf(422), "CANNOT_INVITE_OWNER");
        }
        String email = request.getEmail() == null ? "" : request.getEmail().trim().toLowerCase();
        if (email.isEmpty() || !email.contains("@") || email.length() > 254) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_EMAIL");
        }

        Event event = eventRepository.findById(eventId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "EVENT_NOT_FOUND"));

        if (event.getPrimaryOrganizerId() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "INVITE_THROUGH_ORGANIZER");
        }

        // người gọi (thành viên ACTIVE của sự kiện) không được mời chính địa chỉ email của mình
        staffAssignmentRepository.findByEventIdAndUserId(eventId, uid)
                .filter(self -> self.getStatus() == StaffAssignmentStatus.ACTIVE)
                .ifPresent(self -> {
                    String callerEmail = self.getEmail();
                    if (callerEmail == null || callerEmail.isBlank()) {
                        try {
                            InternalUserResponse callerUser = userInternalServiceClient.getUserById(uid);
                            callerEmail = callerUser == null ? null : callerUser.getEmail();
                        } catch (Exception ignored) {
                            // không biết email của người gọi nên không có gì để so sánh
                        }
                    }
                    if (callerEmail != null && callerEmail.equalsIgnoreCase(email)) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "CANNOT_INVITE_YOURSELF");
                    }
                });

        StaffAssignment existing = pick(staffAssignmentRepository.findAllByEventIdAndEmail(eventId, email));
        requireInvitable(existing);
        requireRoomForAnotherSend(eventId);

        // gọi User Service để tìm tài khoản của người được mời, hoặc tạo mới (chưa có mật khẩu dùng được)
        EventMemberInviteRequest lookup = new EventMemberInviteRequest();
        lookup.setEmail(email);
        lookup.setRole(request.getRole());
        UserInviteResponse inviteRes = userInternalServiceClient.inviteUser(lookup);
        if (existing == null) {
            // dòng được ghi không có email (bù dữ liệu cho chủ sự kiện) thì tìm theo tài khoản
            existing = pick(staffAssignmentRepository.findAllByEventIdAndUserId(eventId, inviteRes.getUserId()));
            requireInvitable(existing);
        }

        LocalDateTime now = LocalDateTime.now();
        StaffAssignment assignment = existing != null ? existing : StaffAssignment.builder().event(event).build();
        assignment.setUserId(inviteRes.getUserId());
        assignment.setEmail(inviteRes.getEmail() != null ? inviteRes.getEmail() : email);
        assignment.setName(inviteRes.getName());
        assignment.setRole(request.getRole());
        assignment.setInvitedBy(uid);
        assignment.setInvitedAt(now);
        assignment.setAssignedAt(now);
        assignment.setRevokedAt(null);
        String token = issueToken(assignment, now);
        assignment.setInvitationResendCount(0);
        try {
            assignment = staffAssignmentRepository.save(assignment);
        } catch (DataIntegrityViolationException raced) {
            // nhờ chỉ mục duy nhất (sự kiện, người), lời mời song song cho cùng một người sẽ thua ở đây
            throw new ResponseStatusException(HttpStatus.CONFLICT, "INVITATION_PENDING");
        }

        publishInvitation(event, assignment, inviteRes.isNewUser(), token);
        return toResponse(assignment, inviteRes.getAvatar());
    }

    /**
     * Gửi lại lời mời đang chờ hoặc đã bị từ chối với token mới. Giữ khoảng cách tối thiểu giữa hai lần gửi, giới hạn số lần gửi lại mỗi lời mời và số lời mời của sự kiện trong ngày.
     * @param eventId id sự kiện
     * @param assignmentId id phân công cần gửi lại
     * @param authorization header Authorization của người gọi (OWNER hoặc ADMIN)
     * @return thông tin thành viên sau khi gửi lại
     * @throws ResponseStatusException 404 {@code MEMBER_NOT_FOUND}, 409 {@code INVITATION_NOT_RESENDABLE} khi lời mời không ở trạng thái gửi lại được
     * @throws RateLimitedException khi gửi quá sớm hoặc hết lượt gửi lại
     */
    EventMemberResponse resendInvitation(String eventId, String assignmentId, String authorization) {
        String uid = accessSupport.userIdFromAuth(authorization);
        accessSupport.requireRole(eventId, uid, StaffRole.OWNER, StaffRole.ADMIN);
        StaffAssignment assignment = staffAssignmentRepository.findById(assignmentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "MEMBER_NOT_FOUND"));
        accessSupport.requireAssignmentOfEvent(assignment, eventId);
        boolean declined = assignment.getStatus() == StaffAssignmentStatus.DECLINED;
        if (assignment.getStatus() != StaffAssignmentStatus.PENDING && !declined) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "INVITATION_NOT_RESENDABLE");
        }
        LocalDateTime now = LocalDateTime.now();
        // lời mời đã bị từ chối khi gửi lại thì bắt đầu đếm số lần gửi từ đầu
        int sent = declined || assignment.getInvitationResendCount() == null ? 0 : assignment.getInvitationResendCount();
        if (assignment.getInvitedAt() != null) {
            LocalDateTime next = assignment.getInvitedAt().plusSeconds(invitations.getResendMinSeconds());
            if (next.isAfter(now)) throw new RateLimitedException(Duration.between(now, next).getSeconds() + 1);
        }
        if (sent >= invitations.getMaxResends()) {
            // hết lượt gửi lại cho lời mời này: chỉ mời lại được sau khi nó hết hạn
            LocalDateTime until = assignment.getInvitationExpiresAt();
            throw new RateLimitedException(until != null && until.isAfter(now) ? Duration.between(now, until).getSeconds() + 1 : 3600);
        }
        requireRoomForAnotherSend(eventId);
        String token = issueToken(assignment, now);
        assignment.setInvitationResendCount(declined ? 0 : sent + 1);
        assignment.setInvitedBy(uid);
        assignment.setInvitedAt(now);
        assignment = staffAssignmentRepository.save(assignment);
        publishInvitation(assignment.getEvent(), assignment, false, token);
        return toResponse(assignment, null);
    }

    /**
     * Trả thông tin lời mời (sự kiện, vai trò, hạn dùng) cho đúng người được mời mà không thay đổi dữ liệu.
     * @param token token lời mời
     * @param authorization header Authorization của người đang đăng nhập
     * @throws ResponseStatusException 404 {@code INVITATION_NOT_FOUND} khi token sai, hết hạn hoặc không dành cho người này
     */
    @Transactional(readOnly = true)
    MemberInvitationPreviewResponse previewInvitation(String token, String authorization) {
        StaffAssignment assignment = openInvitation(token, authorization);
        return new MemberInvitationPreviewResponse(assignment.getEvent().getId(), assignment.getEvent().getTitle(),
                assignment.getRole(), assignment.getInvitationExpiresAt(), "PENDING");
    }

    /**
     * Chấp nhận lời mời: phân công chuyển sang {@code ACTIVE}, ghi lại thời điểm tham gia và hủy token.
     * @param token token lời mời
     * @param authorization header Authorization của người được mời
     * @return sự kiện và vai trò vừa tham gia
     * @throws ResponseStatusException 404 {@code INVITATION_NOT_FOUND} khi lời mời không hợp lệ
     */
    @Transactional
    MemberInvitationAcceptResponse acceptInvitation(String token, String authorization) {
        StaffAssignment assignment = openInvitation(token, authorization);
        assignment.setStatus(StaffAssignmentStatus.ACTIVE);
        assignment.setAssignedAt(LocalDateTime.now());
        clearToken(assignment);
        staffAssignmentRepository.save(assignment);
        return new MemberInvitationAcceptResponse(assignment.getEvent().getId(), assignment.getRole());
    }

    /**
     * Từ chối lời mời: phân công chuyển sang {@code DECLINED} và token bị hủy.
     * @param token token lời mời
     * @param authorization header Authorization của người được mời
     * @throws ResponseStatusException 404 {@code INVITATION_NOT_FOUND} khi lời mời không hợp lệ
     */
    @Transactional
    void declineInvitation(String token, String authorization) {
        StaffAssignment assignment = openInvitation(token, authorization);
        assignment.setStatus(StaffAssignmentStatus.DECLINED);
        clearToken(assignment);
        staffAssignmentRepository.save(assignment);
    }

    /** Mỗi người chỉ ứng với một dòng: nếu dữ liệu cũ có nhiều dòng thì ưu tiên thành viên đang hoạt động, rồi đến lời mời đang chờ. */
    private static StaffAssignment pick(List<StaffAssignment> rows) {
        if (rows == null || rows.isEmpty()) return null;
        return rows.stream().filter(r -> r.getStatus() == StaffAssignmentStatus.ACTIVE).findFirst()
                .or(() -> rows.stream().filter(r -> r.getStatus() == StaffAssignmentStatus.PENDING).findFirst())
                .orElse(rows.get(0));
    }

    /** Giới hạn số lời mời và lần gửi lại của mỗi sự kiện trong 24 giờ, đếm trực tiếp từ các dòng phân công. */
    private void requireRoomForAnotherSend(String eventId) {
        LocalDateTime since = LocalDateTime.now().minusHours(24);
        if (staffAssignmentRepository.invitationsSentSince(eventId, since) >= invitations.getMaxPerEventPerDay()) {
            LocalDateTime first = staffAssignmentRepository.firstInvitationSince(eventId, since);
            long wait = first == null ? 3600 : Duration.between(LocalDateTime.now(), first.plusHours(24)).getSeconds();
            throw new RateLimitedException(wait);
        }
    }

    /** Người đã là thành viên, hoặc còn lời mời đang chờ, thì không được mời lại. */
    private void requireInvitable(StaffAssignment existing) {
        if (existing == null) return;
        StaffAssignmentStatus status = existing.getStatus();
        if (status == StaffAssignmentStatus.PENDING && "PENDING".equals(existing.statusLabel())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "INVITATION_PENDING");
        }
        if (status == StaffAssignmentStatus.ACTIVE) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "ALREADY_MEMBER");
        }
        // lời mời hết hạn hoặc bị từ chối, hay thành viên đã bị khóa, được mời lại trên cùng một dòng
    }

    /**
     * Sinh token lời mời mới, đặt phân công về {@code PENDING} và lưu mã băm cùng hạn dùng.
     * @param assignment phân công được mời
     * @param now thời điểm gửi
     * @return token gốc, chỉ để gửi cho người được mời
     */
    private String issueToken(StaffAssignment assignment, LocalDateTime now) {
        String token = InvitationTokens.newToken();
        assignment.setStatus(StaffAssignmentStatus.PENDING);
        assignment.setInvitationTokenHash(InvitationTokens.hash(token));
        assignment.setInvitationExpiresAt(now.plusHours(invitations.getTtlHours()));
        return token;
    }

    /** Xóa mã băm và hạn dùng của token để lời mời không dùng lại được. */
    private void clearToken(StaffAssignment assignment) {
        assignment.setInvitationTokenHash(null);
        assignment.setInvitationExpiresAt(null);
    }

    /** Phát thông báo lời mời lên Kafka (topic {@code notification.event.member.invitation}) để notification-service gửi email. Lỗi gửi chỉ ghi log, không làm hỏng việc mời. */
    private void publishInvitation(Event event, StaffAssignment assignment, boolean isNewUser, String token) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("eventId", event.getId());
        payload.put("eventTitle", event.getTitle());
        payload.put("email", assignment.getEmail());
        payload.put("name", assignment.getName());
        payload.put("role", assignment.getRole().name());
        payload.put("isNewUser", isNewUser);
        payload.put("invitationToken", token);
        payload.put("invitationExpiresAt", String.valueOf(assignment.getInvitationExpiresAt()));
        try {
            kafkaTemplate.send("notification.event.member.invitation", payload);
        } catch (Exception e) {
            log.warn("Failed to send the member invitation notification ({})", e.getClass().getSimpleName());
        }
    }

    /** Chuyển phân công thành response; hạn lời mời chỉ có khi còn {@code PENDING}. */
    private EventMemberResponse toResponse(StaffAssignment assignment, String avatar) {
        return EventMemberResponse.builder()
                .id(assignment.getId())
                .name(assignment.getName())
                .email(assignment.getEmail())
                .avatar(avatar)
                .role(assignment.getRole())
                .status(assignment.statusLabel())
                .addedAt(assignment.getAssignedAt())
                .invitationExpiresAt(assignment.getStatus() == StaffAssignmentStatus.PENDING ? assignment.getInvitationExpiresAt() : null)
                .build();
    }

    /** Lời mời mà người đang đăng nhập được phép trả lời; mọi trường hợp khác đều trả cùng một lỗi 404 để không lộ thông tin gì. */
    private StaffAssignment openInvitation(String token, String authorization) {
        ResponseStatusException notFound = new ResponseStatusException(HttpStatus.NOT_FOUND, "INVITATION_NOT_FOUND");
        String uid = accessSupport.userIdFromAuth(authorization);
        if (token == null || token.isBlank() || token.length() > 200) throw notFound;
        StaffAssignment assignment = staffAssignmentRepository.findByInvitationTokenHash(InvitationTokens.hash(token.trim()))
                .orElseThrow(() -> notFound);
        if (assignment.getStatus() != StaffAssignmentStatus.PENDING || !"PENDING".equals(assignment.statusLabel())
                || assignment.getUserId() == null || !assignment.getUserId().equals(uid)) {
            throw notFound;
        }
        return assignment;
    }
}

