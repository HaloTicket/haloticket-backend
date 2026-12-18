package com.haloticket.event_service.event.service;

import com.haloticket.event_service.shared.authz.EventAccessService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.event_service.shared.authz.EventPermissions;
import com.haloticket.event_service.shared.authz.Permission;
import com.haloticket.event_service.event.dto.EventCreateRequest;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.catalogconfig.entity.EventCategory;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.entity.EventShowtime;
import com.haloticket.event_service.event.model.EventApprovalStatus;
import com.haloticket.event_service.event.model.EventOrganizerStatus;
import com.haloticket.event_service.event.model.EventStatus;
import com.haloticket.event_service.event.model.TicketSyncStatus;
import com.haloticket.event_service.catalogconfig.repository.EventCategoryRepository;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.organizer.authz.OrganizerAccessService;
import com.haloticket.event_service.organizer.service.OrganizerOperationalStatus;
import com.haloticket.event_service.organizer.authz.OrganizerPermission;
import com.haloticket.event_service.organizer.entity.OrganizerMember;
import com.haloticket.event_service.organizer.model.OrganizerMemberRole;
import com.haloticket.event_service.organizer.model.OrganizerMembershipStatus;
import com.haloticket.event_service.organizer.model.OrganizerVerificationStatus;
import com.haloticket.event_service.organizer.repository.OrganizerMemberRepository;
import com.haloticket.event_service.organizer.service.OrganizerSlugger;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Objects;

/**
 * Các giao dịch cơ sở dữ liệu ngắn khi lưu sự kiện. Là bean riêng để {@link Transactional} thật sự có hiệu lực ({@code EventServiceImpl}
 * điều phối nhưng không dùng transaction, và chỉ gọi ticket-service sau khi giao dịch này đã commit).
 */
@Component
@RequiredArgsConstructor
public class EventCatalogWriter {

    /** Sự kiện đã lưu và trạng thái duyệt mà nó có trước lần lưu này. */
    public record Saved(Event event, EventApprovalStatus oldApprovalStatus) {}

    private final EventRepository eventRepository;
    private final EventCategoryRepository eventCategoryRepository;
    private final EventOrganizerRepository eventOrganizerRepository;
    private final EventPermissions eventPermissions;
    private final OrganizerMemberRepository organizerMemberRepository;
    private final OrganizerAccessService organizerAccessService;
    private final OrganizerSlugger organizerSlugger;
    private final ObjectMapper objectMapper;
    private final EventNotificationSupport notifications;

    /** Ai được sửa sự kiện: OWNER hoặc ADMIN của sự kiện (phân công ACTIVE) hoặc admin nền tảng. */
    boolean mayEdit(Event event, String userId) {
        return eventPermissions.forUser(userId, event.getId(), EventAccessService.isPlatformAdmin())
                .has(Permission.EVENT_EDIT);
    }

    /**
     * Tạo hoặc cập nhật hồ sơ sự kiện và khai báo Ban tổ chức trong cùng giao dịch. Sự kiện đã duyệt khi sửa sẽ chuyển sang {@code UPDATE_PENDING} (hoặc {@code DRAFT} nếu lưu nháp); sự kiện mới hoặc chưa duyệt chuyển {@code PENDING} hay {@code DRAFT} theo {@code status}.
     * @param request dữ liệu sự kiện; có {@code eventId} thì là cập nhật
     * @param uid id người dùng thực hiện
     * @return sự kiện đã lưu cùng trạng thái duyệt trước đó
     * @throws ResponseStatusException 404 {@code EVENT_NOT_FOUND}, 403 {@code EVENT_OWNERSHIP_REQUIRED} khi không có quyền sửa
     * @throws IllegalArgumentException khi thời gian kết thúc không sau thời gian bắt đầu
     */
    @Transactional
    public Saved save(EventCreateRequest request, String uid) {
        Event eventToSave;
        String draftKey = clean(request.getClientDraftKey());
        if (draftKey != null && !draftKey.matches("[0-9a-fA-F-]{36}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_DRAFT_KEY");
        }
        if (request.getEventId() != null && !request.getEventId().isBlank()) {
            eventToSave = eventRepository.findByIdForUpdate(request.getEventId())
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "EVENT_NOT_FOUND"));
            if (!mayEdit(eventToSave, uid)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "EVENT_OWNERSHIP_REQUIRED");
            }
        } else {
            eventToSave = draftKey == null ? new Event() : eventRepository.findDraftForUpdate(uid, draftKey).orElseGet(Event::new);
            if (eventToSave.getId() != null && (eventToSave.getDraftDeletedAt() != null
                    || eventToSave.getEventApprovalStatus() != EventApprovalStatus.DRAFT)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "DRAFT_KEY_NO_LONGER_EDITABLE");
            }
        }

        EventApprovalStatus initialApproval = eventToSave.getEventApprovalStatus();
        if ("DRAFT".equalsIgnoreCase(request.getStatus()) &&
                (initialApproval == EventApprovalStatus.PENDING || initialApproval == EventApprovalStatus.APPROVED
                        || initialApproval == EventApprovalStatus.UPDATE_PENDING || isPublished(eventToSave))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "EVENT_DRAFT_STATE_CHANGED");
        }

        // phân giải hồ sơ nhà tổ chức theo organizerId tường minh hoặc kế thừa/legacy
        boolean isNewEvent = eventToSave.getId() == null;
        if (isNewEvent) {
            eventToSave.setCreatedBy(uid);
            eventToSave.setClientDraftKey(draftKey);
        }

        List<EventOrganizer> organizers = new ArrayList<>();
        EventOrganizer organizer = resolveOrganizer(request, eventToSave, uid);
        if (organizer != null) {
            organizers.add(organizer);
            eventToSave.setPrimaryOrganizerId(organizer.getId());
        }

        if (Boolean.TRUE.equals(eventToSave.getRegisterNewOrganizer())) {
            eventToSave.setPrimaryOrganizerId(null);
            eventToSave.setOrganizers(new ArrayList<>());
        }

        // tìm danh mục
        EventCategory category = null;
        if (request.getCategoryId() != null) {
            category = eventCategoryRepository.findById(request.getCategoryId()).orElse(null);
        }
        if (category == null && request.getCategoryName() != null) {
            category = eventCategoryRepository.findByNameContainingIgnoreCase(request.getCategoryName()).orElse(null);
        }

        String eventTitle = (request.getTitle() != null && !request.getTitle().trim().isEmpty())
                ? request.getTitle()
                : "";

        eventToSave.setTitle(eventTitle);
        eventToSave.setDescription(request.getDescription());
        eventToSave.setLocationType(request.getLocationType());
        eventToSave.setLocationName(request.getLocationName());
        eventToSave.setCity(request.getCity());
        eventToSave.setWard(request.getWard());
        eventToSave.setAddress(request.getAddress());
        if (request.getThumbnailUrl() != null)
            eventToSave.setThumbnailUrl(request.getThumbnailUrl());
        if (request.getBannerUrl() != null)
            eventToSave.setBannerUrl(request.getBannerUrl());
        if (request.getGalleryImages() != null) {
            if (eventToSave.getGalleryImages() == null) {
                eventToSave.setGalleryImages(new ArrayList<>(request.getGalleryImages()));
            } else {
                eventToSave.getGalleryImages().clear();
                eventToSave.getGalleryImages().addAll(request.getGalleryImages());
            }
        }
        LocalDateTime startEvt = request.getStartTime() != null ? request.getStartTime()
                : LocalDateTime.now().plusDays(30);
        LocalDateTime endEvt = request.getEndTime() != null ? request.getEndTime()
                : LocalDateTime.now().plusDays(30).plusHours(4);
        if (endEvt.isBefore(startEvt) || endEvt.isEqual(startEvt)) {
            throw new IllegalArgumentException(
                    "Thời gian kết thúc sự kiện phải diễn ra sau thời gian bắt đầu sự kiện!");
        }
        eventToSave.setStartTime(startEvt);
        eventToSave.setEndTime(endEvt);
        eventToSave.setIsPrivate(request.getIsPrivate());
        eventToSave.setConfirmationMessage(request.getConfirmationMessage());
        eventToSave.setEnableCustomQuestions(request.getEnableCustomQuestions());
        eventToSave.setQuestionScope(request.getQuestionScope());

        if (request.getShowtimes() != null && !request.getShowtimes().isEmpty()) {
            if (eventToSave.getShowtimes() == null) {
                eventToSave.setShowtimes(new ArrayList<>());
            }

            Map<String, EventShowtime> existingShowtimes = new java.util.HashMap<>();
            for (EventShowtime st : eventToSave.getShowtimes()) {
                existingShowtimes.put(st.getId(), st);
            }

            List<EventShowtime> updatedShowtimes = new ArrayList<>();

            for (EventCreateRequest.EventShowtimeRequest stReq : request.getShowtimes()) {
                EventShowtime st = null;
                if (stReq.getId() != null && existingShowtimes.containsKey(stReq.getId())) {
                    st = existingShowtimes.get(stReq.getId());
                } else {
                    // không khớp id thì dự phòng so khớp theo tên
                    for (EventShowtime existing : existingShowtimes.values()) {
                        if (existing.getName() != null && existing.getName().equals(stReq.getName())) {
                            st = existing;
                            break;
                        }
                    }
                }

                if (st != null) {
                    st.setName(stReq.getName());
                    st.setStartTime(stReq.getStartTime() != null ? stReq.getStartTime() : startEvt);
                    st.setEndTime(stReq.getEndTime() != null ? stReq.getEndTime() : endEvt);
                    st.setSaleStartTime(stReq.getSaleStartTime());
                    st.setSaleEndTime(stReq.getSaleEndTime());
                } else {
                    st = EventShowtime.builder()
                            .event(eventToSave)
                            .name(stReq.getName())
                            .startTime(stReq.getStartTime() != null ? stReq.getStartTime() : startEvt)
                            .endTime(stReq.getEndTime() != null ? stReq.getEndTime() : endEvt)
                            .saleStartTime(stReq.getSaleStartTime())
                            .saleEndTime(stReq.getSaleEndTime())
                            .build();
                }
                updatedShowtimes.add(st);
            }
            eventToSave.getShowtimes().clear();
            eventToSave.getShowtimes().addAll(updatedShowtimes);
        }
        Double minTicketPrice = null;
        boolean flatShowtimeTickets = false;
        try {
            if (request.getTickets() != null && !request.getTickets().isEmpty()) {
                eventToSave.setTicketsData(objectMapper.writeValueAsString(request.getTickets()));
                for (EventCreateRequest.TicketCreateRequest t : request.getTickets()) {
                    if (t != null && t.getPrice() != null) {
                        if (minTicketPrice == null || t.getPrice() < minTicketPrice) {
                            minTicketPrice = t.getPrice();
                        }
                    }
                }
            } else if (request.getShowtimes() != null) {
                List<EventCreateRequest.TicketCreateRequest> allStTickets = new ArrayList<>();
                for (EventCreateRequest.EventShowtimeRequest st : request.getShowtimes()) {
                    if (st.getTickets() != null && !st.getTickets().isEmpty()) {
                        allStTickets.addAll(st.getTickets());
                        for (EventCreateRequest.TicketCreateRequest t : st.getTickets()) {
                            if (t != null && t.getPrice() != null) {
                                if (minTicketPrice == null || t.getPrice() < minTicketPrice) {
                                    minTicketPrice = t.getPrice();
                                }
                            }
                        }
                    }
                }
                if (!allStTickets.isEmpty()) {
                    eventToSave.setTicketsData(objectMapper.writeValueAsString(allStTickets));
                    flatShowtimeTickets = true;
                }
            }
        } catch (Exception e) {
            System.out.println("DEBUG: Exception serializing tickets: " + e.getMessage());
        }
        if (minTicketPrice != null) {
            eventToSave.setMinPrice(minTicketPrice);
        }

        try {
            if (request.getCustomQuestions() != null) {
                eventToSave.setCustomQuestionsData(objectMapper.writeValueAsString(request.getCustomQuestions()));
            }
        } catch (Exception e) {
            System.out.println("DEBUG: Exception serializing questions: " + e.getMessage());
        }

        EventApprovalStatus oldApprovalStatus = eventToSave.getEventApprovalStatus();

        if (oldApprovalStatus == EventApprovalStatus.APPROVED || oldApprovalStatus == EventApprovalStatus.UPDATE_PENDING
                || isPublished(eventToSave)) {
            eventToSave.setEventApprovalStatus(EventApprovalStatus.UPDATE_PENDING);
        } else if (request.getStatus() != null && !request.getStatus().trim().isEmpty()) {
            boolean isDraft = "DRAFT".equalsIgnoreCase(request.getStatus());
            eventToSave.setEventStatus(isDraft ? EventStatus.DRAFT : EventStatus.PENDING);
            eventToSave.setEventApprovalStatus(isDraft ? EventApprovalStatus.DRAFT : EventApprovalStatus.PENDING);
        } else if (eventToSave.getEventStatus() == null) {
            eventToSave.setEventStatus(EventStatus.DRAFT);
            eventToSave.setEventApprovalStatus(EventApprovalStatus.DRAFT);
        }

        if ("DRAFT".equalsIgnoreCase(request.getStatus()) || initialApproval == EventApprovalStatus.DRAFT
                || initialApproval == null || Boolean.TRUE.equals(eventToSave.getRegisterNewOrganizer())) {
            savePayoutDraft(eventToSave, request);
        }
        eventToSave.setCategory(category);
        if (organizer != null) {
            eventToSave.setOrganizers(organizers);
        }

        Event saved;
        try {
            saved = isNewEvent && draftKey != null ? eventRepository.saveAndFlush(eventToSave) : eventRepository.save(eventToSave);
        } catch (org.springframework.dao.DataIntegrityViolationException failure) {
            if (!isNewEvent || draftKey == null) throw failure;
            throw new ResponseStatusException(HttpStatus.CONFLICT, "DRAFT_SAVE_CONFLICT", failure);
        }

        if (saved.getEventApprovalStatus() == EventApprovalStatus.PENDING && oldApprovalStatus != EventApprovalStatus.PENDING) {
            Map<String, Object> variables = Map.of("eventId", saved.getId());
            notifications.publish("ADMIN", "NEW_EVENT_APPROVAL", "Sự kiện mới cần duyệt",
                    "Sự kiện " + saved.getTitle() + " vừa được gửi yêu cầu phê duyệt.", variables);
            notifications.publish(uid, "ORGANIZER_APPLICATION_SUBMITTED", "Đã gửi hồ sơ sự kiện",
                    "Bạn có thể theo dõi kết quả kiểm duyệt tại Sự kiện của tôi.",
                    Map.of("eventId", saved.getId(), "deepLink", "/organizer/my-events"));
        }

        if (flatShowtimeTickets) {
            stampShowtimeIds(saved, request);
        }
        // đọc sẵn mọi dữ liệu response cần: response được dựng sau khi giao dịch này đã kết thúc
        if (saved.getShowtimes() != null) saved.getShowtimes().size();
        if (saved.getGalleryImages() != null) saved.getGalleryImages().size();
        if (saved.getOrganizers() != null) saved.getOrganizers().size();
        return new Saved(saved, oldApprovalStatus);
    }

    private void savePayoutDraft(Event event, EventCreateRequest request) {
        Map<String, String> payout = new java.util.LinkedHashMap<>();
        payout.put("accountHolder", request.getAccountHolder());
        payout.put("accountNumber", request.getAccountNumber());
        payout.put("bankName", request.getBankName());
        payout.put("bankBranch", request.getBankBranch());
        payout.put("businessType", request.getBusinessType());
        payout.put("taxName", request.getTaxName());
        payout.put("taxCode", request.getTaxCode());
        payout.put("taxAddress", request.getTaxAddress());
        if (payout.values().stream().allMatch(Objects::isNull)) return;
        try {
            String snapshot = objectMapper.writeValueAsString(payout);
            if (!Objects.equals(event.getDraftPayoutData(), snapshot)) {
                event.setDraftPayoutData(snapshot);
                event.setDraftPayoutSynced(clean(request.getAccountNumber()) != null ? false : null);
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalStateException("Could not save payout draft", failure);
        }
    }

    @Transactional
    public void markDraftPayoutSynced(String eventId, String expectedSnapshot) {
        eventRepository.findByIdForUpdate(eventId)
                .filter(event -> Boolean.FALSE.equals(event.getDraftPayoutSynced())
                        && Objects.equals(event.getDraftPayoutData(), expectedSnapshot))
                .ifPresent(event -> event.setDraftPayoutSynced(true));
    }

    @Transactional
    public void deleteDraft(String eventId, String userId) {
        Event event = eventRepository.findByIdForUpdate(eventId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "EVENT_NOT_FOUND"));
        if (event.getDraftDeletedAt() != null && Objects.equals(event.getCreatedBy(), userId)) return;
        if (!Objects.equals(event.getCreatedBy(), userId) || !mayEdit(event, userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "EVENT_OWNERSHIP_REQUIRED");
        }
        if (event.getEventApprovalStatus() != EventApprovalStatus.DRAFT || event.getEventStatus() != EventStatus.DRAFT) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "EVENT_NOT_DRAFT");
        }
        event.setDraftDeletedAt(LocalDateTime.now());
        event.setDraftPayoutData(null);
        event.setDraftPayoutSynced(null);
        eventRepository.save(event);
    }

    /**
     * Bản chụp vé riêng của từng suất diễn là một danh sách phẳng; mỗi vé nay mang thêm id suất diễn để lần đồng bộ lại có thể
     * gửi cho mỗi suất đúng vé của nó. Suất được xác định bằng cách so tên với các suất đã lưu.
     */
    private void stampShowtimeIds(Event saved, EventCreateRequest request) {
        if (saved.getShowtimes() == null) return;
        List<EventCreateRequest.TicketCreateRequest> flat = new ArrayList<>();
        for (EventCreateRequest.EventShowtimeRequest stReq : request.getShowtimes()) {
            if (stReq.getTickets() == null || stReq.getTickets().isEmpty()) continue;
            String showtimeId = null;
            for (EventShowtime st : saved.getShowtimes()) {
                if (st.getName() != null && st.getName().equals(stReq.getName())) {
                    showtimeId = st.getId();
                    break;
                }
            }
            for (EventCreateRequest.TicketCreateRequest t : stReq.getTickets()) {
                EventCreateRequest.TicketCreateRequest copy = TicketPayloads.copy(t);
                if (showtimeId != null) copy.setShowtimeId(showtimeId);
                flat.add(copy);
            }
        }
        try {
            if (!flat.isEmpty()) saved.setTicketsData(objectMapper.writeValueAsString(flat));
        } catch (Exception e) {
            System.out.println("DEBUG: Exception serializing tickets: " + e.getMessage());
        }
    }

    /**
     * Giao dịch ngắn ghi kết quả đồng bộ vé lên sự kiện. Thành công thì xóa lỗi và ghi thời điểm đồng bộ; thất bại thì lưu mã lỗi (cắt 64 ký tự).
     *
     * @param eventId id sự kiện; không tồn tại thì không làm gì
     * @param status kết quả đồng bộ
     * @param error mã lỗi khi thất bại, có thể null
     */
    @Transactional
    public void markSync(String eventId, TicketSyncStatus status, String error) {
        eventRepository.findById(eventId).ifPresent(event -> {
            event.setTicketsSyncStatus(status);
            event.setTicketsSyncError(status == TicketSyncStatus.SYNCED ? null : truncate(error));
            event.setTicketsSyncedAt(status == TicketSyncStatus.SYNCED ? LocalDateTime.now() : event.getTicketsSyncedAt());
            eventRepository.save(event);
        });
    }

    /** Cắt chuỗi còn tối đa 64 ký tự; null giữ nguyên. */
    private static String truncate(String s) {
        return s == null || s.length() <= 64 ? s : s.substring(0, 64);
    }

    private static boolean isPublished(Event event) {
        return event.getEventStatus() == EventStatus.APPROVED || event.getEventStatus() == EventStatus.LIVE
                || event.getEventStatus() == EventStatus.COMPLETED;
    }

    private EventOrganizer resolveOrganizer(EventCreateRequest request, Event event, String userId) {
        String selectedId = clean(request.getOrganizerId());
        boolean newRegistration = Boolean.TRUE.equals(request.getRegisterNewOrganizer());
        if (selectedId != null && newRegistration) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "ORGANIZER_SELECTION_INVALID");
        }

        String currentId = OrganizerAccessService.resolvePrimaryOrganizerId(event);
        requireOperationalOrganizer(currentId);
        EventApprovalStatus approval = event.getEventApprovalStatus();
        boolean established = approval == EventApprovalStatus.APPROVED || approval == EventApprovalStatus.UPDATE_PENDING
                || isPublished(event);
        if (established && (newRegistration || (selectedId != null && !Objects.equals(currentId, selectedId)))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "EVENT_ORGANIZER_CHANGE_NOT_ALLOWED");
        }
        if (selectedId != null) {
            if (!Objects.equals(currentId, selectedId) && !organizerAccessService
                    .forUser(userId, selectedId, EventAccessService.isPlatformAdmin())
                    .has(OrganizerPermission.ORGANIZER_EVENT_CREATE)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "ORGANIZER_ACCESS_DENIED");
            }
            EventOrganizer existing = eventOrganizerRepository.findByIdForUpdate(selectedId)
                    .filter(o -> o.getStatus() != EventOrganizerStatus.REVOKED)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ORGANIZER_NOT_FOUND"));
            OrganizerOperationalStatus.requireOperational(existing);
            clearApplication(event);
            return existing;
        }
        if (!newRegistration && currentId != null) {
            return eventOrganizerRepository.findById(currentId).orElse(null);
        }
        if (!newRegistration && event.getOrganizers() != null && !event.getOrganizers().isEmpty()) {
            return null;
        }
        event.setRegisterNewOrganizer(true);
        event.setDraftOrganizerName(clean(request.getOrganizerName()));
        event.setDraftOrganizerInfo(clean(request.getOrganizerInfo()));
        event.setDraftOrganizerLogo(clean(request.getOrganizerLogo()));
        event.setDraftOrganizerContact(clean(request.getOrganizerContact()));
        if (event.getDraftOrganizerName() != null && event.getDraftOrganizerName().length() > 80) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_ORGANIZER_NAME");
        }
        if ("PENDING".equalsIgnoreCase(request.getStatus())) validateApplication(event);
        return null;
    }

    void requireOperationalOrganizer(String organizerId) {
        if (organizerId != null) {
            OrganizerOperationalStatus.requireOperational(eventOrganizerRepository.findByIdForUpdate(organizerId).orElse(null));
        }
    }

    /** Returns true only when a new organizer was created. */
    boolean approveOrganizerApplication(Event event) {
        if (!Boolean.TRUE.equals(event.getRegisterNewOrganizer())) return false;
        validateApplication(event);
        String userId = event.getCreatedBy();
        if (userId == null || userId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "ORGANIZER_APPLICANT_NOT_FOUND");
        }
        String name = event.getDraftOrganizerName().strip();
        String nameKey = name.toLowerCase(Locale.ROOT);
        var matches = eventOrganizerRepository.findByNameForApproval(nameKey);
        if (matches.size() > 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "ORGANIZER_NAME_AMBIGUOUS");
        }
        if (!matches.isEmpty()) {
            EventOrganizer existing = matches.get(0);
            if (!userId.equals(existing.getUserId())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "ORGANIZER_NAME_ALREADY_EXISTS");
            }
            if ("ARTIST".equals(existing.publicProfileKind())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "ORGANIZER_PROFILE_KIND_INVALID");
            }
            OrganizerOperationalStatus.requireOperational(existing);
            // Legacy profiles may have no membership records. Never override an explicit role or revocation.
            var member = organizerMemberRepository.findByOrganizerIdAndUserId(existing.getId(), userId);
            if (member.isPresent() && (member.get().getRole() != OrganizerMemberRole.OWNER
                    || member.get().getMembershipStatus() != OrganizerMembershipStatus.ACTIVE)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "ORGANIZER_OWNER_INACTIVE");
            }
            linkOrganizer(event, existing);
            return false;
        }
        EventOrganizer organizer;
        try {
            organizer = eventOrganizerRepository.saveAndFlush(EventOrganizer.builder()
                    .userId(userId)
                    .name(name)
                    .registrationNameKey(nameKey)
                    .description(event.getDraftOrganizerInfo())
                    .avatarUrl(event.getDraftOrganizerLogo())
                    .contactInformation(event.getDraftOrganizerContact())
                    .slug(organizerSlugger.uniqueSlug(name))
                    .verificationStatus(OrganizerVerificationStatus.UNVERIFIED)
                    .status(EventOrganizerStatus.ACTIVE)
                    .build());
        } catch (org.springframework.dao.DataIntegrityViolationException duplicate) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "ORGANIZER_REGISTRATION_CONFLICT", duplicate);
        }
        organizerMemberRepository.save(OrganizerMember.builder()
                .organizerId(organizer.getId())
                .userId(userId)
                .role(OrganizerMemberRole.OWNER)
                .membershipStatus(OrganizerMembershipStatus.ACTIVE)
                .joinedAt(LocalDateTime.now())
                .build());
        linkOrganizer(event, organizer);
        return true;
    }

    private static void linkOrganizer(Event event, EventOrganizer organizer) {
        event.setPrimaryOrganizerId(organizer.getId());
        if (event.getOrganizers() == null) event.setOrganizers(new ArrayList<>());
        if (event.getOrganizers().stream().noneMatch(o -> organizer.getId().equals(o.getId()))) {
            event.getOrganizers().add(organizer);
        }
        clearApplication(event);
    }

    private static void validateApplication(Event event) {
        if (event.getDraftOrganizerName() == null || event.getDraftOrganizerInfo() == null) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "ORGANIZER_APPLICATION_INCOMPLETE");
        }
    }

    private static void clearApplication(Event event) {
        event.setRegisterNewOrganizer(false);
        event.setDraftOrganizerName(null);
        event.setDraftOrganizerInfo(null);
        event.setDraftOrganizerLogo(null);
        event.setDraftOrganizerContact(null);
    }

    private static String clean(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}
