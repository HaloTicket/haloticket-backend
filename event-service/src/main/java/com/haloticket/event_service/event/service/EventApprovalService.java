package com.haloticket.event_service.event.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.haloticket.event_service.event.dto.EventResponse;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.model.EventApprovalStatus;
import com.haloticket.event_service.event.model.EventStatus;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.member.model.StaffAssignmentStatus;
import com.haloticket.event_service.member.model.StaffRole;
import com.haloticket.event_service.member.repository.StaffAssignmentRepository;
import com.haloticket.event_service.organizer.authz.OrganizerAccessService;
import com.haloticket.event_service.organizer.service.OrganizerOperationalStatus;
import com.haloticket.event_service.shared.client.BookingInternalServiceClient;
import com.haloticket.event_service.shared.client.BookingStatsResponse;
import com.haloticket.event_service.shared.client.OrganizerEligibilityResponse;
import com.haloticket.event_service.shared.client.UserInternalServiceClient;
import com.haloticket.event_service.shared.client.UserServiceClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;

/** Xử lý quy trình kiểm duyệt sự kiện: liệt kê theo trạng thái, phê duyệt, từ chối, thu hồi phê duyệt và hủy yêu cầu duyệt. */
@Component
class EventApprovalService {

    private static final Logger log = LoggerFactory.getLogger(EventApprovalService.class);

    private final EventRepository eventRepository;
    private final StaffAssignmentRepository staffAssignmentRepository;
    private final UserServiceClient userServiceClient;
    private final UserInternalServiceClient userInternalServiceClient;
    private final BookingInternalServiceClient bookingStatsClient;
    private final EventResponseMapper responseMapper;
    private final EventNotificationSupport notificationSupport;
    private final EventCatalogWriter catalogWriter;
    private final ObjectMapper objectMapper;

    @Autowired
    EventApprovalService(
            EventRepository eventRepository,
            StaffAssignmentRepository staffAssignmentRepository,
            UserServiceClient userServiceClient,
            UserInternalServiceClient userInternalServiceClient,
            ObjectProvider<BookingInternalServiceClient> bookingStatsClientProvider,
            EventResponseMapper responseMapper,
            EventNotificationSupport notificationSupport,
            EventCatalogWriter catalogWriter,
            ObjectMapper objectMapper) {
        this(eventRepository, staffAssignmentRepository, userServiceClient, userInternalServiceClient,
                bookingStatsClientProvider != null ? bookingStatsClientProvider.getIfAvailable() : null,
                responseMapper, notificationSupport, catalogWriter, objectMapper);
    }

    EventApprovalService(
            EventRepository eventRepository,
            StaffAssignmentRepository staffAssignmentRepository,
            UserServiceClient userServiceClient,
            UserInternalServiceClient userInternalServiceClient,
            BookingInternalServiceClient bookingStatsClient,
            EventResponseMapper responseMapper,
            EventNotificationSupport notificationSupport) {
        this(eventRepository, staffAssignmentRepository, userServiceClient, userInternalServiceClient,
                bookingStatsClient, responseMapper, notificationSupport, null, new ObjectMapper());
    }

    private EventApprovalService(
            EventRepository eventRepository,
            StaffAssignmentRepository staffAssignmentRepository,
            UserServiceClient userServiceClient,
            UserInternalServiceClient userInternalServiceClient,
            BookingInternalServiceClient bookingStatsClient,
            EventResponseMapper responseMapper,
            EventNotificationSupport notificationSupport,
            EventCatalogWriter catalogWriter,
            ObjectMapper objectMapper) {
        this.eventRepository = eventRepository;
        this.staffAssignmentRepository = staffAssignmentRepository;
        this.userServiceClient = userServiceClient;
        this.userInternalServiceClient = userInternalServiceClient;
        this.bookingStatsClient = bookingStatsClient;
        this.responseMapper = responseMapper;
        this.notificationSupport = notificationSupport;
        this.catalogWriter = catalogWriter;
        this.objectMapper = objectMapper;
    }

    /** Lấy sự kiện theo trạng thái duyệt (không phân biệt hoa thường, {@code ALL} hoặc null là tất cả bản đã gửi duyệt, bỏ qua {@code DRAFT}), sắp mới nhất trước. */
    List<EventResponse> getApprovalEvents(String status) {
        List<Event> events = eventRepository.findAll().stream()
                .filter(event -> event.getDraftDeletedAt() == null)
                .toList();
        if (status == null || "ALL".equalsIgnoreCase(status.trim())) {
            events = events.stream()
                    .filter(e -> e.getEventApprovalStatus() != null
                            && e.getEventApprovalStatus() != EventApprovalStatus.DRAFT)
                    .collect(Collectors.toList());
        } else {
            events = events.stream()
                    .filter(e -> e.getEventApprovalStatus() != null
                            && e.getEventApprovalStatus().name().equalsIgnoreCase(status.trim()))
                    .collect(Collectors.toList());
        }
        return events.stream()
                .sorted((a, b) -> {
                    if (a.getCreatedAt() != null && b.getCreatedAt() != null) {
                        return b.getCreatedAt().compareTo(a.getCreatedAt());
                    }
                    return b.getId().compareTo(a.getId());
                })
                .map(responseMapper::toApprovalResponse)
                .collect(Collectors.toList());
    }

    /**
     * Duyệt sự kiện: đặt trạng thái {@code APPROVED}, cấp vai trò ORGANIZER cho chủ sự kiện và gửi thông báo (khác nhau giữa duyệt lần đầu và duyệt bản cập nhật).
     * @param id id sự kiện
     * @return sự kiện sau khi duyệt
     * @throws RuntimeException khi không tìm thấy sự kiện
     */
    @Transactional
    public EventResponse approveEvent(String id) {
        Event event = lockForDecision(id);
        EventApprovalStatus previous = event.getEventApprovalStatus();
        if (previous == EventApprovalStatus.APPROVED) return responseMapper.toEventResponse(event);
        requirePending(previous);

        if (catalogWriter == null) OrganizerOperationalStatus.requireOperational(OrganizerOperationalStatus.primaryOrganizer(event));
        else catalogWriter.requireOperationalOrganizer(OrganizerAccessService.resolvePrimaryOrganizerId(event));
        boolean registration = Boolean.TRUE.equals(event.getRegisterNewOrganizer());
        boolean createdOrganizer = false;
        if (registration) {
            if (Boolean.FALSE.equals(event.getDraftPayoutSynced())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "ORGANIZER_PAYOUT_SYNC_PENDING");
            }
            createdOrganizer = catalogWriter.approveOrganizerApplication(event);
        }
        event.setEventApprovalStatus(EventApprovalStatus.APPROVED);
        if (previous != EventApprovalStatus.UPDATE_PENDING) {
            event.setEventStatus(EventStatus.APPROVED);
            if (event.getSalesAuthorizedAt() == null) event.setSalesAuthorizedAt(Instant.now());
        }
        if (!Boolean.FALSE.equals(event.getDraftPayoutSynced())) {
            event.setDraftPayoutData(null);
            event.setDraftPayoutSynced(null);
        }
        event.setRejectionReason(null);
        event.setRejectionNotes(null);
        recordDecision(event, "APPROVED", previous, null, null);
        Event saved = eventRepository.save(event);

        String recipient = registration ? saved.getCreatedBy() : notificationSupport.recipientOf(saved);
        if (createdOrganizer) notificationSupport.enqueueOrganizerRoleGrant(recipient);
        notificationSupport.notifyApprovalDecision(saved, recipient, previous, createdOrganizer);
        return responseMapper.toEventResponse(saved);
    }

    @Transactional
    public EventResponse rejectEvent(String id, String reason, String notes, boolean requestChanges) {
        Event event = lockForDecision(id);
        if (event.getEventApprovalStatus() == EventApprovalStatus.REJECTED) {
            return responseMapper.toEventResponse(event);
        }
        EventApprovalStatus previous = event.getEventApprovalStatus();
        requirePending(previous);
        if ((requestChanges && (reason == null || reason.isBlank())) || (reason != null && reason.length() > 2000)
                || (notes != null && notes.length() > 10000)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "EVENT_MODERATION_REASON_INVALID");
        }
        event.setEventApprovalStatus(EventApprovalStatus.REJECTED);
        event.setRejectionReason(reason);
        event.setRejectionNotes(notes);
        recordDecision(event, requestChanges ? "CHANGES_REQUESTED" : "REJECTED", previous, reason, notes);
        Event saved = eventRepository.save(event);
        String recipient = notificationSupport.recipientOf(saved);
        notificationSupport.notifyRejection(saved, recipient, reason, notes, requestChanges,
                previous == EventApprovalStatus.UPDATE_PENDING);
        return responseMapper.toEventResponse(saved);
    }

    private void recordDecision(Event event, String action, EventApprovalStatus fromStatus, String reason, String notes) {
        try {
            ArrayNode history = event.getModerationHistory() == null ? objectMapper.createArrayNode()
                    : (ArrayNode) objectMapper.readTree(event.getModerationHistory());
            var auth = SecurityContextHolder.getContext().getAuthentication();
            history.add(objectMapper.valueToTree(new EventResponse.ModerationDecision(
                    action, fromStatus.name(), auth == null ? null : auth.getName(), Instant.now().toString(), reason, notes)));
            event.setModerationHistory(history.toString());
        } catch (com.fasterxml.jackson.core.JsonProcessingException malformedHistory) {
            throw new IllegalStateException("EVENT_MODERATION_HISTORY_INVALID", malformedHistory);
        }
    }

    private Event lockForDecision(String id) {
        return (catalogWriter == null ? eventRepository.findById(id) : eventRepository.findByIdForUpdate(id))
                .filter(event -> event.getDraftDeletedAt() == null)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "EVENT_NOT_FOUND"));
    }

    private static void requirePending(EventApprovalStatus status) {
        if (status != EventApprovalStatus.PENDING && status != EventApprovalStatus.UPDATE_PENDING) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "EVENT_APPROVAL_NOT_PENDING");
        }
    }

    /**
     * Thu hồi phê duyệt, đưa sự kiện về {@code PENDING}. Chỉ áp dụng cho sự kiện đã duyệt và chưa bán vé nào.
     * @param id id sự kiện
     * @param reason lý do thu hồi, có thể null
     * @return sự kiện sau khi thu hồi
     * @throws ResponseStatusException 400 khi sự kiện chưa được duyệt, 409 khi đã có vé bán ra, 503 khi không kiểm tra được số vé đã bán
     */
    @Transactional
    public EventResponse revertApproval(String id, String reason) {
        Event event = lockForDecision(id);

        if (event.getEventApprovalStatus() != EventApprovalStatus.APPROVED) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Chỉ có thể hoàn tác sự kiện đã được phê duyệt.");
        }
        requireNoTicketsSold(id);

        event.setEventApprovalStatus(EventApprovalStatus.PENDING);
        event.setEventStatus(EventStatus.PENDING);
        event.setRejectionReason(reason != null ? reason : "Hoàn tác phê duyệt nhầm bởi Quản trị viên");
        recordDecision(event, "APPROVAL_REVERTED", EventApprovalStatus.APPROVED, event.getRejectionReason(), null);
        Event saved = eventRepository.save(event);

        String recipientUserId = notificationSupport.recipientOf(saved);
        notificationSupport.publish(recipientUserId, "EVENT_APPROVAL_REVERTED", "Thu hồi phê duyệt sự kiện",
                "Phê duyệt cho sự kiện \"" + saved.getTitle() + "\" đã được Quản trị viên thu hồi để kiểm duyệt lại. Lý do: "
                        + (reason != null && !reason.isBlank() ? reason : "Xem xét điều chỉnh lại thông tin."));

        return responseMapper.toEventResponse(saved);
    }

    /**
     * Chủ sự kiện rút yêu cầu duyệt đang chờ, đưa sự kiện về {@code DRAFT} và báo admin.
     * @param id id sự kiện
     * @param authorization header Authorization của người gọi
     * @return sự kiện sau khi rút
     * @throws ResponseStatusException 403 khi không phải chủ sự kiện, 409 khi đang ở trạng thái cập nhật chờ duyệt, 400 khi không ở trạng thái chờ duyệt
     */
    @Transactional
    public EventResponse cancelApprovalRequest(String id, String authorization) {
        Event event = lockForDecision(id);

        OrganizerEligibilityResponse eligibility = EventServiceImpl.requireApplicant(userServiceClient, authorization);
        String uid = eligibility.userId();
        boolean mayWithdraw = catalogWriter != null ? catalogWriter.mayEdit(event, uid)
                : uid.equals(event.getCreatedBy()) || staffAssignmentRepository.findByEventId(id).stream().anyMatch(a ->
                        a.getRole() == StaffRole.OWNER && a.getStatus() == StaffAssignmentStatus.ACTIVE
                        && uid.equals(a.getUserId()));
        if (!mayWithdraw) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Bạn không phải chủ sở hữu của sự kiện này.");
        }

        if (event.getEventApprovalStatus() == EventApprovalStatus.UPDATE_PENDING) {
            // các chỉnh sửa của sự kiện đã duyệt đã có hiệu lực trong lúc chờ xem xét; nếu cho hủy thì chúng được giữ lại mà không qua duyệt
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Sự kiện đang mở bán với nội dung cập nhật chờ duyệt. Vui lòng chờ quản trị viên xử lý hoặc chỉnh sửa lại nội dung.");
        }
        if (event.getEventApprovalStatus() != EventApprovalStatus.PENDING) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Chỉ có thể hoàn tác yêu cầu duyệt khi sự kiện đang ở trạng thái chờ duyệt.");
        }

        event.setEventApprovalStatus(EventApprovalStatus.DRAFT);
        event.setEventStatus(EventStatus.DRAFT);
        Event saved = eventRepository.save(event);

        notificationSupport.publish("ADMIN", "EVENT_APPROVAL_CANCELLED", "Hủy yêu cầu duyệt sự kiện",
                "Ban tổ chức đã thu hồi yêu cầu phê duyệt cho sự kiện \"" + saved.getTitle() + "\".");

        return responseMapper.toEventResponse(saved);
    }

    /** Thu hồi phê duyệt sẽ để người mua giữ vé của một sự kiện không còn được duyệt, nên chỉ cho thu hồi khi chưa bán vé nào. */
    private void requireNoTicketsSold(String eventId) {
        if (bookingStatsClient == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Chưa kiểm tra được số vé đã bán, vui lòng thử lại.");
        }
        BookingStatsResponse stats;
        try {
            stats = bookingStatsClient.getEventBookingStats(eventId);
        } catch (Exception e) {
            log.warn("Cannot read the sold tickets of event {} before reverting its approval: {}", eventId, e.getMessage());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Chưa kiểm tra được số vé đã bán, vui lòng thử lại.");
        }
        long sold = stats == null ? 0 : stats.getTotalTicketsSold();
        if (sold > 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Sự kiện đã bán " + sold + " vé nên không thể hoàn tác phê duyệt. Hãy xử lý các đơn đã bán trước.");
        }
    }
}

