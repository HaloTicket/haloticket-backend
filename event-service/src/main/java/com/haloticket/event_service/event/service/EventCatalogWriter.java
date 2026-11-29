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
import com.haloticket.event_service.member.entity.StaffAssignment;
import com.haloticket.event_service.event.model.EventApprovalStatus;
import com.haloticket.event_service.event.model.EventOrganizerStatus;
import com.haloticket.event_service.event.model.EventStatus;
import com.haloticket.event_service.member.model.StaffAssignmentStatus;
import com.haloticket.event_service.member.model.StaffRole;
import com.haloticket.event_service.event.model.TicketSyncStatus;
import com.haloticket.event_service.catalogconfig.repository.EventCategoryRepository;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.organizer.authz.OrganizerAccessService;
import com.haloticket.event_service.organizer.authz.OrganizerPermission;
import com.haloticket.event_service.organizer.authz.OrganizerRolePermissions;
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

    /** Ai được sửa sự kiện: OWNER hoặc ADMIN của sự kiện (phân công ACTIVE) hoặc admin nền tảng. */
    private boolean mayEdit(Event event, String userId) {
        return eventPermissions.forUser(userId, event.getId(), EventAccessService.isPlatformAdmin())
                .has(Permission.EVENT_EDIT);
    }

    /**
     * Tạo mới hoặc cập nhật sự kiện trong một giao dịch: hồ sơ nhà tổ chức, phân công OWNER cho người tạo, danh mục, thông tin cơ bản, ảnh, suất diễn, bản chụp vé, giá thấp nhất, câu hỏi tùy chỉnh và trạng thái duyệt. Sự kiện đã duyệt khi sửa sẽ chuyển sang {@code UPDATE_PENDING} (hoặc {@code DRAFT} nếu lưu nháp); sự kiện mới hoặc chưa duyệt chuyển {@code PENDING} hay {@code DRAFT} theo {@code status}.
     * @param request dữ liệu sự kiện; có {@code eventId} thì là cập nhật
     * @param uid id người dùng thực hiện
     * @return sự kiện đã lưu cùng trạng thái duyệt trước đó
     * @throws ResponseStatusException 404 {@code EVENT_NOT_FOUND}, 403 {@code EVENT_OWNERSHIP_REQUIRED} khi không có quyền sửa
     * @throws IllegalArgumentException khi thời gian kết thúc không sau thời gian bắt đầu
     */
    @Transactional
    public Saved save(EventCreateRequest request, String uid) {
        Event eventToSave;
        if (request.getEventId() != null && !request.getEventId().isBlank()) {
            eventToSave = eventRepository.findById(request.getEventId())
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "EVENT_NOT_FOUND"));
            if (!mayEdit(eventToSave, uid)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "EVENT_OWNERSHIP_REQUIRED");
            }
        } else {
            eventToSave = new Event();
        }

        // phân giải hồ sơ nhà tổ chức theo organizerId tường minh hoặc kế thừa/legacy
        boolean isNewEvent = eventToSave.getId() == null;
        if (isNewEvent) {
            eventToSave.setCreatedBy(uid);
        }

        List<EventOrganizer> organizers = new ArrayList<>();
        EventOrganizer organizer = resolveAndPersistOrganizer(request, eventToSave, uid);
        if (organizer != null) {
            organizers.add(organizer);
            eventToSave.setPrimaryOrganizerId(organizer.getId());
        }

        // tự tạo phân công OWNER cho người tạo, trong cùng lần lưu với sự kiện
        if (eventToSave.getId() == null) {
            StaffAssignment staff = StaffAssignment.builder()
                    .event(eventToSave)
                    .userId(uid)
                    .name(request.getOrganizerName())
                    .role(StaffRole.OWNER)
                    .status(StaffAssignmentStatus.ACTIVE)
                    .build();
            if (eventToSave.getStaffAssignments() == null) {
                eventToSave.setStaffAssignments(new ArrayList<>());
            }
            eventToSave.getStaffAssignments().add(staff);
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

        if (oldApprovalStatus == EventApprovalStatus.APPROVED || oldApprovalStatus == EventApprovalStatus.UPDATE_PENDING) {
            boolean isDraft = "DRAFT".equalsIgnoreCase(request.getStatus());
            if (isDraft) {
                eventToSave.setEventStatus(EventStatus.DRAFT);
                eventToSave.setEventApprovalStatus(EventApprovalStatus.DRAFT);
            } else {
                eventToSave.setEventStatus(EventStatus.APPROVED);
                eventToSave.setEventApprovalStatus(EventApprovalStatus.UPDATE_PENDING);
            }
        } else if (request.getStatus() != null && !request.getStatus().trim().isEmpty()) {
            boolean isDraft = "DRAFT".equalsIgnoreCase(request.getStatus());
            eventToSave.setEventStatus(isDraft ? EventStatus.DRAFT : EventStatus.PENDING);
            eventToSave.setEventApprovalStatus(isDraft ? EventApprovalStatus.DRAFT : EventApprovalStatus.PENDING);
        } else if (eventToSave.getEventStatus() == null) {
            eventToSave.setEventStatus(EventStatus.DRAFT);
            eventToSave.setEventApprovalStatus(EventApprovalStatus.DRAFT);
        }

        eventToSave.setCategory(category);
        if (organizer != null) {
            eventToSave.setOrganizers(organizers);
        }

        Event saved = eventRepository.save(eventToSave);

        if (flatShowtimeTickets) {
            stampShowtimeIds(saved, request);
        }
        // đọc sẵn mọi dữ liệu response cần: response được dựng sau khi giao dịch này đã kết thúc
        if (saved.getShowtimes() != null) saved.getShowtimes().size();
        if (saved.getGalleryImages() != null) saved.getGalleryImages().size();
        if (saved.getOrganizers() != null) saved.getOrganizers().size();
        return new Saved(saved, oldApprovalStatus);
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

    private EventOrganizer resolveAndPersistOrganizer(EventCreateRequest request, Event eventToSave, String uid) {
        boolean platformAdmin = EventAccessService.isPlatformAdmin();

        // Case A: request chỉ định tường minh organizerId
        if (request.getOrganizerId() != null && !request.getOrganizerId().isBlank()) {
            String requestedOrgId = request.getOrganizerId().trim();
            if (!organizerAccessService.forUser(uid, requestedOrgId, platformAdmin)
                    .has(OrganizerPermission.ORGANIZER_UPDATE)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "ORGANIZER_ACCESS_DENIED");
            }
            EventOrganizer org = eventOrganizerRepository.findById(requestedOrgId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ORGANIZER_NOT_FOUND"));
            applyOrganizerUpdatesIfPresent(org, request);
            if (org.getSlug() == null || org.getSlug().isBlank()) {
                org.setSlug(organizerSlugger.uniqueSlug(org.getName()));
            }
            return eventOrganizerRepository.save(org);
        }

        // Case B: chỉnh sửa sự kiện đã tồn tại mà không truyền organizerId
        if (eventToSave.getId() != null) {
            if (eventToSave.getPrimaryOrganizerId() != null && !eventToSave.getPrimaryOrganizerId().isBlank()) {
                EventOrganizer existingOrg = eventOrganizerRepository.findById(eventToSave.getPrimaryOrganizerId())
                        .orElse(null);
                if (existingOrg != null) {
                    boolean canEditOrg = platformAdmin
                            || organizerAccessService.forUser(uid, existingOrg.getId(), false)
                                    .has(OrganizerPermission.ORGANIZER_UPDATE);
                    if (canEditOrg) {
                        applyOrganizerUpdatesIfPresent(existingOrg, request);
                        if (existingOrg.getSlug() == null || existingOrg.getSlug().isBlank()) {
                            existingOrg.setSlug(organizerSlugger.uniqueSlug(existingOrg.getName()));
                        }
                        return eventOrganizerRepository.save(existingOrg);
                    }
                    return existingOrg;
                }
            }

            List<EventOrganizer> legacyOrgs = eventToSave.getOrganizers();
            if (legacyOrgs != null && legacyOrgs.size() == 1 && legacyOrgs.get(0) != null) {
                EventOrganizer single = legacyOrgs.get(0);
                boolean canEditOrg = platformAdmin
                        || organizerAccessService.forUser(uid, single.getId(), false)
                                .has(OrganizerPermission.ORGANIZER_UPDATE);
                if (canEditOrg) {
                    applyOrganizerUpdatesIfPresent(single, request);
                    if (single.getSlug() == null || single.getSlug().isBlank()) {
                        single.setSlug(organizerSlugger.uniqueSlug(single.getName()));
                    }
                    return eventOrganizerRepository.save(single);
                }
                return single;
            }
            // Sự kiện kế thừa mơ hồ (0 hoặc >1 BTC liên kết): giữ nguyên primaryOrganizerId = null và liên kết cũ để đối soát.
            return null;
        }

        // Case C: tạo mới sự kiện mà không truyền organizerId -> chỉ chọn hồ sơ khi duy nhất và có quyền hợp lệ
        List<OrganizerMember> allMemberships = organizerMemberRepository.findByUserId(uid);
        List<String> updatableOrgIds = allMemberships.stream()
                .filter(m -> m.getMembershipStatus() == OrganizerMembershipStatus.ACTIVE
                        && OrganizerRolePermissions.of(m.getRole()).contains(OrganizerPermission.ORGANIZER_UPDATE))
                .map(OrganizerMember::getOrganizerId)
                .distinct()
                .toList();
        List<EventOrganizer> authorizedOrgs = updatableOrgIds.isEmpty()
                ? List.of()
                : eventOrganizerRepository.findByIdIn(updatableOrgIds).stream()
                        .filter(o -> o.getStatus() != EventOrganizerStatus.REVOKED)
                        .toList();

        if (authorizedOrgs.size() == 1) {
            EventOrganizer singleOrg = authorizedOrgs.get(0);
            applyOrganizerUpdatesIfPresent(singleOrg, request);
            if (singleOrg.getSlug() == null || singleOrg.getSlug().isBlank()) {
                singleOrg.setSlug(organizerSlugger.uniqueSlug(singleOrg.getName()));
            }
            return eventOrganizerRepository.save(singleOrg);
        }
        if (authorizedOrgs.size() > 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "ORGANIZER_SELECTION_REQUIRED");
        }

        // Không có tư cách BTC hợp lệ: nếu đã từng có membership (revoked/suspended/thiếu quyền) hoặc có hồ sơ cũ chưa di trú -> từ chối
        if (!allMemberships.isEmpty() || !eventOrganizerRepository.findByUserIdOrderByCreatedAtDesc(uid).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "ORGANIZER_ACCESS_DENIED");
        }

        // Người dùng hoàn toàn mới chưa từng có hồ sơ/membership BTC nào: tạo hồ sơ đầu tiên cùng OWNER ACTIVE
        EventOrganizer organizer = EventOrganizer.builder()
                .userId(uid)
                .name(request.getOrganizerName())
                .description(request.getOrganizerInfo())
                .avatarUrl(request.getOrganizerLogo())
                .slug(organizerSlugger.uniqueSlug(request.getOrganizerName()))
                .verificationStatus(OrganizerVerificationStatus.UNVERIFIED)
                .status(EventOrganizerStatus.ACTIVE)
                .build();
        organizer = eventOrganizerRepository.save(organizer);
        organizerMemberRepository.save(OrganizerMember.builder()
                .organizerId(organizer.getId())
                .userId(uid)
                .role(OrganizerMemberRole.OWNER)
                .membershipStatus(OrganizerMembershipStatus.ACTIVE)
                .invitedBy(uid)
                .joinedAt(LocalDateTime.now())
                .build());
        return organizer;
    }

    private static void applyOrganizerUpdatesIfPresent(EventOrganizer organizer, EventCreateRequest request) {
        if (request.getOrganizerName() != null && !request.getOrganizerName().trim().isEmpty()) {
            organizer.setName(request.getOrganizerName().trim());
        }
        if (request.getOrganizerInfo() != null) {
            organizer.setDescription(request.getOrganizerInfo());
        }
        if (request.getOrganizerLogo() != null) {
            organizer.setAvatarUrl(request.getOrganizerLogo());
        }
    }
}
