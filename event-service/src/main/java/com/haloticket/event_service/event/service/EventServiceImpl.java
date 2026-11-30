package com.haloticket.event_service.event.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.event_service.catalogconfig.dto.EventCategoryResponse;
import com.haloticket.event_service.catalogconfig.repository.EventCategoryRepository;
import com.haloticket.event_service.event.dto.EventCreateRequest;
import com.haloticket.event_service.event.dto.EventResponse;
import com.haloticket.event_service.event.dto.EventSearchPage;
import com.haloticket.event_service.event.dto.OrganizerDto;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventShowtime;
import com.haloticket.event_service.event.exception.TicketSyncFailedException;
import com.haloticket.event_service.event.exception.TicketSyncRejectedException;
import com.haloticket.event_service.event.model.EventApprovalStatus;
import com.haloticket.event_service.event.model.TicketSyncStatus;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.event.repository.SearchLogRepository;
import com.haloticket.event_service.event.search.EventSearchCriteria;
import com.haloticket.event_service.event.service.TicketSyncService.Batch;
import com.haloticket.event_service.member.repository.StaffAssignmentRepository;
import com.haloticket.event_service.shared.authz.EventPermissions;
import com.haloticket.event_service.shared.client.OrganizerEligibilityResponse;
import com.haloticket.event_service.shared.client.OrganizerPayoutAccountRequest;
import com.haloticket.event_service.shared.client.PaymentServiceClient;
import com.haloticket.event_service.shared.client.TicketServiceClient;
import com.haloticket.event_service.shared.client.UserInternalServiceClient;
import com.haloticket.event_service.shared.client.UserServiceClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/** Cài đặt nghiệp vụ sự kiện: lưu sự kiện, đồng bộ vé sang ticket-service và điều phối tìm kiếm, kiểm duyệt, phản hồi. */
@Service
public class EventServiceImpl implements EventService {

    private static final Logger log = LoggerFactory.getLogger(EventServiceImpl.class);

    private final EventRepository eventRepository;
    private final EventOrganizerRepository eventOrganizerRepository;
    private final PaymentServiceClient paymentServiceClient;
    private final UserServiceClient userServiceClient;
    private final EventCatalogWriter catalogWriter;
    private final TicketSyncService ticketSyncService;
    private final ObjectMapper objectMapper;
    private final EventResponseMapper responseMapper;
    private final EventNotificationSupport notificationSupport;
    private final EventSearchService searchService;
    private final EventApprovalService approvalService;
    private final EventPermissions eventPermissions;

    @Autowired
    public EventServiceImpl(
            EventRepository eventRepository,
            EventOrganizerRepository eventOrganizerRepository,
            PaymentServiceClient paymentServiceClient,
            UserServiceClient userServiceClient,
            EventCatalogWriter catalogWriter,
            TicketSyncService ticketSyncService,
            ObjectMapper objectMapper,
            EventResponseMapper responseMapper,
            EventNotificationSupport notificationSupport,
            EventSearchService searchService,
            EventApprovalService approvalService,
            EventPermissions eventPermissions) {
        this.eventRepository = eventRepository;
        this.eventOrganizerRepository = eventOrganizerRepository;
        this.paymentServiceClient = paymentServiceClient;
        this.userServiceClient = userServiceClient;
        this.catalogWriter = catalogWriter;
        this.ticketSyncService = ticketSyncService;
        this.objectMapper = objectMapper;
        this.responseMapper = responseMapper;
        this.notificationSupport = notificationSupport;
        this.searchService = searchService;
        this.approvalService = approvalService;
        this.eventPermissions = eventPermissions;
    }

    /** Constructor thuận tiện cho unit test khởi tạo trực tiếp không qua Spring context. */
    EventServiceImpl(
            EventRepository eventRepository,
            EventCategoryRepository eventCategoryRepository,
            EventOrganizerRepository eventOrganizerRepository,
            SearchLogRepository searchLogRepository,
            TicketServiceClient ticketServiceClient,
            PaymentServiceClient paymentServiceClient,
            UserServiceClient userServiceClient,
            UserInternalServiceClient userInternalServiceClient,
            StaffAssignmentRepository staffAssignmentRepository,
            EventCatalogWriter catalogWriter,
            TicketSyncService ticketSyncService,
            ObjectMapper objectMapper) {
        this.eventRepository = eventRepository;
        this.eventOrganizerRepository = eventOrganizerRepository;
        this.paymentServiceClient = paymentServiceClient;
        this.userServiceClient = userServiceClient;
        this.catalogWriter = catalogWriter;
        this.ticketSyncService = ticketSyncService;
        this.objectMapper = objectMapper;
        this.responseMapper = new EventResponseMapper(
                eventRepository, staffAssignmentRepository, ticketServiceClient, objectMapper);
        this.notificationSupport = new EventNotificationSupport(
                staffAssignmentRepository, objectMapper,
                (com.haloticket.event_service.shared.client.NotificationServiceClient) null,
                (org.springframework.kafka.core.KafkaTemplate<String, Object>) null);
        this.searchService = new EventSearchService(
                eventRepository, eventCategoryRepository, searchLogRepository, responseMapper);
        this.eventPermissions = null;
        this.approvalService = new EventApprovalService(
                eventRepository, staffAssignmentRepository, userServiceClient, userInternalServiceClient,
                (com.haloticket.event_service.shared.client.BookingInternalServiceClient) null,
                responseMapper, notificationSupport);
    }

    /**
     * Cố ý không dùng transaction: sự kiện được lưu trong một giao dịch ngắn bởi {@link EventCatalogWriter} (bean riêng), rồi
     * mới gọi ticket-service bên ngoài mọi giao dịch cơ sở dữ liệu. Sau khi lưu, đồng bộ vé, đồng bộ tài khoản nhận tiền sang
     * payment-service và thông báo admin khi sự kiện vừa gửi duyệt hoặc vừa cập nhật.
     *
     * @param request dữ liệu sự kiện; có {@code eventId} thì là cập nhật
     * @param authorization header Authorization của nhà tổ chức
     * @return sự kiện sau khi lưu, null nếu request null
     * @throws ResponseStatusException 403 {@code EKYC_REQUIRED} khi chưa đủ điều kiện nhà tổ chức, 503 {@code EKYC_STATUS_UNAVAILABLE} khi không kiểm tra được
     * @throws TicketSyncFailedException khi đồng bộ vé thất bại (sự kiện vẫn đã được lưu)
     * @throws TicketSyncRejectedException khi ticket-service từ chối nội dung vé
     */
    @Override
    public EventResponse createEvent(EventCreateRequest request, String authorization) {
        if (request == null)
            return null;

        String uid = "DRAFT".equalsIgnoreCase(request.getStatus())
                ? requireApplicant(userServiceClient, authorization).userId()
                : requireEligibleOrganizer(userServiceClient, authorization).userId();

        EventCatalogWriter.Saved result = catalogWriter.save(request, uid);
        Event saved = result.event();
        EventApprovalStatus oldApprovalStatus = result.oldApprovalStatus();

        // sự kiện có suất diễn chỉ đồng bộ theo từng suất; không có suất diễn thì đồng bộ một lần với showtimeId = null
        List<Batch> batches = TicketPayloads.batches(saved.getShowtimes(), request.getTickets(),
                st -> ownTicketsOf(st, request));
        RuntimeException syncFailure = null;
        try {
            syncAndMark(saved, batches);
        } catch (TicketSyncFailedException | TicketSyncRejectedException e) {
            syncFailure = e; // sự kiện vẫn được lưu và phần còn lại vẫn chạy; lỗi chỉ được ném cho bên gọi ở cuối
        }
        if (saved.getEventApprovalStatus() != EventApprovalStatus.DRAFT
                && syncPayoutAccountToPaymentService(uid, request, authorization)
                && Boolean.FALSE.equals(saved.getDraftPayoutSynced())) {
            catalogWriter.markDraftPayoutSynced(saved.getId(), saved.getDraftPayoutData());
        }

        boolean isUpdatedApproval = (oldApprovalStatus == EventApprovalStatus.APPROVED || oldApprovalStatus == EventApprovalStatus.UPDATE_PENDING)
                && saved.getEventApprovalStatus() == EventApprovalStatus.UPDATE_PENDING;

        if (isUpdatedApproval) {
            notificationSupport.publish("ADMIN", "EVENT_UPDATED", "Sự kiện cập nhật thông tin",
                    "Sự kiện \"" + saved.getTitle() + "\" đã được Ban tổ chức cập nhật thông tin và cần xem xét.");
        }

        if (syncFailure != null) throw syncFailure;
        return responseMapper.toEventResponse(saved);
    }

    /**
     * Cập nhật sự kiện có sẵn bằng cách gán {@code eventId} vào request rồi dùng lại luồng của {@link #createEvent}.
     * @param id id sự kiện cần cập nhật
     * @param request dữ liệu mới, null được coi như request rỗng
     * @param authorization header Authorization của nhà tổ chức
     * @return sự kiện sau khi lưu
     */
    @Override
    public EventResponse updateEvent(String id, EventCreateRequest request, String authorization) {
        if (request == null) {
            request = new EventCreateRequest();
        }
        request.setEventId(id);
        return createEvent(request, authorization);
    }

    @Override
    public void deleteDraft(String id, String authorization) {
        catalogWriter.deleteDraft(id, requireApplicant(userServiceClient, authorization).userId());
    }

    /** Gửi lại bản chụp {@code ticketsData} đã lưu sang ticket-service (ở đó là upsert). Quyền do nơi gọi kiểm tra. Ném 409 {@code NO_TICKETS_TO_SYNC} khi không có vé nào để gửi. */
    @Override
    public EventResponse resyncTickets(String eventId) {
        Event event = eventRepository.findById(eventId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "EVENT_NOT_FOUND"));
        List<EventCreateRequest.TicketCreateRequest> snapshot = parseSnapshot(event.getTicketsData());
        List<EventShowtime> showtimes = event.getShowtimes();
        List<EventCreateRequest.TicketCreateRequest> eventLevel = snapshot;
        if (showtimes != null && !showtimes.isEmpty()) {
            java.util.Set<String> ids = showtimes.stream().map(EventShowtime::getId).collect(Collectors.toSet());
            eventLevel = snapshot.stream()
                    .filter(t -> t.getShowtimeId() == null || t.getShowtimeId().isBlank() || !ids.contains(t.getShowtimeId()))
                    .collect(Collectors.toList());
        }
        List<Batch> batches = TicketPayloads.batches(showtimes, eventLevel,
                st -> snapshot.stream().filter(t -> st.getId() != null && st.getId().equals(t.getShowtimeId()))
                        .collect(Collectors.toList()));
        if (batches.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "NO_TICKETS_TO_SYNC");
        }
        syncAndMark(event, batches);
        return responseMapper.toEventResponse(event);
    }

    /** Lấy hồ sơ nhà tổ chức tạo gần nhất của người gọi. Mọi lỗi (chưa đủ điều kiện, không gọi được dịch vụ) đều trả null. */
    @Override
    public OrganizerDto getOrganizerProfile(String authorization) {
        try {
            String userId = requireEligibleOrganizer(userServiceClient, authorization).userId();
            return eventOrganizerRepository.findFirstByUserIdOrderByCreatedAtDesc(userId)
                    .map(org -> OrganizerDto.builder()
                            .id(org.getId())
                            .name(org.getName())
                            .avatar(org.getAvatarUrl())
                            .description(org.getDescription())
                            .build())
                    .orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    /** Lấy các sự kiện mà người gọi có phân công ACTIVE (mọi vai trò). Không xác định được người dùng thì trả danh sách rỗng. */
    @Override
    public List<EventResponse> getMyEvents(String authorization) {
        String callerId = requireApplicant(userServiceClient, authorization).userId();
        return eventRepository.findMyEvents(callerId).stream()
                .map(event -> {
                    EventResponse response = responseMapper.toEventSummary(event);
                    if (callerId.equals(event.getCreatedBy())) {
                        if (event.getEventApprovalStatus() == EventApprovalStatus.DRAFT) {
                            response.setClientDraftKey(event.getClientDraftKey());
                        }
                        if (Boolean.TRUE.equals(event.getRegisterNewOrganizer())) {
                            response.setDraftPayoutSynced(event.getDraftPayoutSynced());
                        }
                    }
                    if (eventPermissions != null) {
                        response.setManagementPermissions(eventPermissions.forUser(callerId, event.getId(), false)
                                .permissions().stream().map(Enum::name).toList());
                    }
                    return response;
                }).toList();
    }

    /** Lấy chi tiết sự kiện theo id; trả về null khi không có sự kiện đó (controller trả 404). Không được thay bằng sự kiện khác. */
    @Override
    public EventResponse getEventById(String id) {
        return eventRepository.findById(id).filter(event -> event.getDraftDeletedAt() == null)
                .map(responseMapper::toEventResponseWithPayoutDraft)
                .orElse(null);
    }

    @Override
    public List<EventResponse> getAllEvents() {
        return searchService.getAllEvents();
    }

    @Override
    public EventSearchPage searchEvents(EventSearchCriteria criteria) {
        return searchService.searchEvents(criteria);
    }

    @Override
    public List<EventCategoryResponse> getAllCategories() {
        return searchService.getAllCategories();
    }

    @Override
    public List<String> getTopSearchedKeywords(int limit) {
        return searchService.getTopSearchedKeywords(limit);
    }

    @Override
    public void logSearchQuery(String query) {
        searchService.logSearchQuery(query);
    }

    @Override
    public List<EventResponse> getApprovalEvents(String status) {
        return approvalService.getApprovalEvents(status);
    }

    @Override
    public EventResponse approveEvent(String id) {
        return approvalService.approveEvent(id);
    }

    @Override
    public EventResponse rejectEvent(String id, String reason, String notes, boolean requestChanges) {
        return approvalService.rejectEvent(id, reason, notes, requestChanges);
    }

    @Override
    public EventResponse revertApproval(String id, String reason) {
        return approvalService.revertApproval(id, reason);
    }

    @Override
    public EventResponse cancelApprovalRequest(String id, String authorization) {
        return approvalService.cancelApprovalRequest(id, authorization);
    }

    /**
     * Kiểm tra với user-service rằng người gọi đủ điều kiện làm nhà tổ chức.
     * @throws ResponseStatusException 403 {@code EKYC_REQUIRED} khi chưa đủ điều kiện, 503 {@code EKYC_STATUS_UNAVAILABLE} khi không gọi được user-service
     */
    static OrganizerEligibilityResponse requireEligibleOrganizer(UserServiceClient userServiceClient, String authorization) {
        try {
            OrganizerEligibilityResponse eligibility = userServiceClient.getOrganizerEligibility(authorization);
            if (eligibility == null || !eligibility.eligible() || eligibility.userId() == null) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "EKYC_REQUIRED");
            }
            return eligibility;
        } catch (ResponseStatusException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "EKYC_STATUS_UNAVAILABLE");
        }
    }

    static OrganizerEligibilityResponse requireApplicant(UserServiceClient client, String authorization) {
        OrganizerEligibilityResponse applicant;
        try {
            applicant = client.getOrganizerEligibility(authorization);
        } catch (feign.FeignException.Unauthorized | feign.FeignException.Forbidden denied) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", denied);
        } catch (Exception unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "USER_SERVICE_UNAVAILABLE", unavailable);
        }
        if (applicant == null || applicant.userId() == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED");
        }
        return applicant;
    }

    /** Đọc bản chụp vé lưu dạng JSON của sự kiện; JSON hỏng hoặc rỗng thì trả danh sách rỗng. */
    private List<EventCreateRequest.TicketCreateRequest> parseSnapshot(String json) {
        if (json == null || json.isBlank()) return new ArrayList<>();
        try {
            List<EventCreateRequest.TicketCreateRequest> parsed = objectMapper.readValue(json,
                    new com.fasterxml.jackson.core.type.TypeReference<List<EventCreateRequest.TicketCreateRequest>>() {});
            // bản chụp cũ có thể chứa dòng giống suất diễn (không có tên vé): đó không phải vé
            return parsed.stream().filter(t -> t != null && t.getName() != null).collect(Collectors.toList());
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    /** Tìm vé riêng của một suất diễn trong request bằng cách so tên suất; trả null nếu suất không khai báo vé riêng. */
    private List<EventCreateRequest.TicketCreateRequest> ownTicketsOf(EventShowtime st, EventCreateRequest request) {
        if (request.getShowtimes() == null || st.getName() == null) return null;
        for (EventCreateRequest.EventShowtimeRequest stReq : request.getShowtimes()) {
            if (st.getName().equals(stReq.getName())) return stReq.getTickets();
        }
        return null;
    }

    /** Đồng bộ rồi ghi {@code SYNCED} hoặc {@code FAILED} lên sự kiện (trong bộ nhớ và trong một giao dịch ngắn). Không có lô nào để gửi thì giữ nguyên trạng thái. */
    private void syncAndMark(Event event, List<Batch> batches) {
        if (batches.isEmpty()) return;
        try {
            ticketSyncService.syncAll(event.getId(), batches);
        } catch (TicketSyncRejectedException rejected) {
            mark(event, TicketSyncStatus.FAILED, rejected.getCode());
            throw rejected;
        } catch (TicketSyncFailedException failed) {
            mark(event, TicketSyncStatus.FAILED, failed.getErrorCode());
            throw failed;
        }
        mark(event, TicketSyncStatus.SYNCED, null);
    }

    /** Ghi trạng thái đồng bộ vé lên đối tượng sự kiện và lưu qua {@code catalogWriter}; lỗi khi lưu chỉ ghi log. */
    private void mark(Event event, TicketSyncStatus status, String error) {
        event.setTicketsSyncStatus(status);
        event.setTicketsSyncError(status == TicketSyncStatus.SYNCED ? null : error);
        if (status == TicketSyncStatus.SYNCED) event.setTicketsSyncedAt(LocalDateTime.now());
        try {
            catalogWriter.markSync(event.getId(), status, error);
        } catch (Exception e) {
            log.warn("Could not record the ticket sync status of event {}", event.getId() == null ? null : event.getId().substring(0, Math.min(8, event.getId().length())));
        }
    }

    /** Đồng bộ tài khoản nhận tiền của nhà tổ chức sang payment-service khi request có chủ tài khoản. Lỗi chỉ in cảnh báo, không làm hỏng việc lưu sự kiện. */
    private boolean syncPayoutAccountToPaymentService(String userId, EventCreateRequest request, String authorization) {
        if (userId == null || request.getAccountHolder() == null || request.getAccountHolder().isBlank()) return false;
        try {
            OrganizerPayoutAccountRequest payoutReq = OrganizerPayoutAccountRequest.builder()
                    .organizerUserId(userId)
                    .accountHolder(request.getAccountHolder())
                    .accountNumber(request.getAccountNumber())
                    .bankName(request.getBankName())
                    .bankBranch(request.getBankBranch())
                    .businessType(request.getBusinessType())
                    .taxName(request.getTaxName())
                    .taxCode(request.getTaxCode())
                    .taxAddress(request.getTaxAddress())
                    .build();

            paymentServiceClient.saveOrUpdatePayoutAccount(authorization, payoutReq);
            return true;
        } catch (Exception e) {
            log.warn("Payout handoff failed for event registration: {}", e.getClass().getSimpleName());
            return false;
        }
    }
}
