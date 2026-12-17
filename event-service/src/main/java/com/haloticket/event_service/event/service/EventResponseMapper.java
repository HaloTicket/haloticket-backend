package com.haloticket.event_service.event.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.event_service.catalogconfig.dto.EventCategoryResponse;
import com.haloticket.event_service.catalogconfig.entity.EventCategory;
import com.haloticket.event_service.event.dto.EventResponse;
import com.haloticket.event_service.event.dto.EventShowtimeDto;
import com.haloticket.event_service.event.dto.OrganizerDto;
import com.haloticket.event_service.event.dto.TicketsSyncDto;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.member.dto.EventMemberResponse;
import com.haloticket.event_service.member.repository.StaffAssignmentRepository;
import com.haloticket.event_service.shared.client.TicketServiceClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Chuyển đổi entity sự kiện và danh mục sang DTO trả về, ghép dữ liệu vé từ ticket-service và đội ngũ sự kiện. */
@Component
public class EventResponseMapper {

    private final EventRepository eventRepository;
    private final StaffAssignmentRepository staffAssignmentRepository;
    private final TicketServiceClient ticketServiceClient;
    private final ObjectMapper objectMapper;
    private final EventOrganizerRepository eventOrganizerRepository;

    EventResponseMapper(
            EventRepository eventRepository,
            StaffAssignmentRepository staffAssignmentRepository,
            TicketServiceClient ticketServiceClient,
            ObjectMapper objectMapper) {
        this(eventRepository, staffAssignmentRepository, ticketServiceClient, objectMapper, null);
    }

    @Autowired
    public EventResponseMapper(
            EventRepository eventRepository,
            StaffAssignmentRepository staffAssignmentRepository,
            TicketServiceClient ticketServiceClient,
            ObjectMapper objectMapper,
            EventOrganizerRepository eventOrganizerRepository) {
        this.eventRepository = eventRepository;
        this.staffAssignmentRepository = staffAssignmentRepository;
        this.ticketServiceClient = ticketServiceClient;
        this.objectMapper = objectMapper;
        this.eventOrganizerRepository = eventOrganizerRepository;
    }

    /** Dựng response đầy đủ của sự kiện: nhà tổ chức, suất diễn, câu hỏi tùy chỉnh, danh sách vé (ưu tiên ticket-service, dự phòng bản chụp cục bộ, bỏ vé ẩn), giá thấp nhất và trạng thái đồng bộ vé. Nếu giá thấp nhất tính được khác giá đang lưu thì cập nhật lại vào sự kiện. */
    public EventResponse toEventResponse(Event event) {
        return toEventResponse(event, true);
    }

    public EventResponse toEventSummary(Event event) {
        EventResponse response = toEventResponse(event, false);
        response.setOrganizerContact(null);
        response.setOrganizerApplicantId(null);
        return response;
    }

    private EventResponse toEventResponse(Event event, boolean includeMembers) {
        if (event == null)
            return null;

        EventOrganizer org = resolveOrganizer(event);
        var organizerScopeId = com.haloticket.event_service.organizer.authz.OrganizerAccessService.resolvePrimaryOrganizerId(event);
        EventOrganizer operatingOrganizer = org != null && organizerScopeId != null && organizerScopeId.equals(org.getId()) ? org : null;
        OrganizerDto organizerDto = null;
        if (org != null) {
            organizerDto = OrganizerDto.builder()
                    .id(org.getId())
                    .userId(org.getUserId())
                    .slug(org.getSlug())
                    .name(org.getName() != null ? org.getName() : "Halo Entertainment")
                    .avatar(org.getAvatarUrl() != null ? org.getAvatarUrl()
                            : "https://images.unsplash.com/photo-1507003211169-0a1dd7228f2d?w=200&q=80")
                    .coverImage(org.getCoverImage())
                    .description(org.getDescription())
                    .verificationStatus(org.getVerificationStatus() != null ? org.getVerificationStatus().name() : null)
                    .joinedYear(org.getCreatedAt() != null ? org.getCreatedAt().getYear() : null)
                    .build();
        }

        String poster = event.getBannerUrl() != null ? event.getBannerUrl() : event.getThumbnailUrl();

        // lấy vé động từ ticket-service, nếu không được thì dùng JSON lưu cục bộ
        boolean[] ticketsUnavailable = new boolean[1];
        Object ticketsObj = fetchTicketsFromTicketService(event.getId(), ticketsUnavailable);
        if (ticketsObj instanceof List<?> list) {
            List<Object> activeTickets = new ArrayList<>();
            for (Object t : list) {
                if (t instanceof Map<?, ?> tMap) {
                    Object status = tMap.get("ticketTypeStatus");
                    if ("HIDDEN".equalsIgnoreCase(String.valueOf(status))) continue;
                    activeTickets.add(t);
                } else {
                    activeTickets.add(t);
                }
            }
            ticketsObj = activeTickets;
        }
        if ((ticketsObj == null || (ticketsObj instanceof List && ((List<?>) ticketsObj).isEmpty()))
                && event.getTicketsData() != null && !event.getTicketsData().trim().isEmpty()) {
            try {
                Object parsed = objectMapper.readValue(event.getTicketsData(), Object.class);
                if (parsed instanceof List<?> list) {
                    List<Object> validTickets = new ArrayList<>();
                    for (Object item : list) {
                        if (item instanceof Map<?, ?> map) {
                            boolean isStaleShowtime = map.containsKey("startTime") && !map.containsKey("price");
                            if (!isStaleShowtime) {
                                validTickets.add(item);
                            }
                        } else {
                            validTickets.add(item);
                        }
                    }
                    ticketsObj = validTickets.isEmpty() ? null : validTickets;
                } else {
                    ticketsObj = parsed;
                }
            } catch (Exception e) {
                ticketsObj = event.getTicketsData();
            }
        }

        Object customQuestionsObj = null;
        if (event.getCustomQuestionsData() != null && !event.getCustomQuestionsData().trim().isEmpty()) {
            try {
                customQuestionsObj = objectMapper.readValue(event.getCustomQuestionsData(), Object.class);
            } catch (Exception e) {
                customQuestionsObj = event.getCustomQuestionsData();
            }
        }

        List<EventShowtimeDto> showtimesDto = null;
        if (event.getShowtimes() != null && !event.getShowtimes().isEmpty()) {
            showtimesDto = event.getShowtimes().stream()
                    .map(st -> EventShowtimeDto.builder()
                            .id(st.getId())
                            .name(st.getName())
                            .startTime(st.getStartTime())
                            .endTime(st.getEndTime())
                            .saleStartTime(st.getSaleStartTime())
                            .saleEndTime(st.getSaleEndTime())
                            .build())
                    .collect(Collectors.toList());
        }

        Double computedMinPrice = null;
        if (ticketsObj instanceof List<?> list && !list.isEmpty()) {
            Double min = null;
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    Object p = map.get("price");
                    if (p != null) {
                        try {
                            double val = Double.parseDouble(p.toString());
                            if (min == null || val < min) min = val;
                        } catch (Exception ignored) {}
                    }
                }
            }
            if (min != null) {
                computedMinPrice = min;
            }
        }
        if (computedMinPrice == null) {
            computedMinPrice = event.getMinPrice();
        } else if (event.getMinPrice() == null || !computedMinPrice.equals(event.getMinPrice())) {
            event.setMinPrice(computedMinPrice);
            try {
                eventRepository.save(event);
            } catch (Exception ignored) {}
        }

        return EventResponse.builder()
                .id(event.getId())
                .title(event.getTitle())
                .description(event.getDescription())
                .descriptionText(event.getDescription())
                .bannerUrl(event.getBannerUrl())
                .thumbnailUrl(event.getThumbnailUrl())
                .posterImage(poster)
                .locationType(event.getLocationType())
                .locationName(event.getLocationName())
                .city(event.getCity())
                .ward(event.getWard())
                .address(event.getAddress())
                .galleryImages(event.getGalleryImages())
                .datesSummary(event.getDatesSummary())
                .extraDaysCount(event.getExtraDaysCount() != null ? event.getExtraDaysCount() : 5)
                .minPrice(computedMinPrice)
                .eventStatus(event.getEventStatus())
                .startTime(event.getStartTime())
                .endTime(event.getEndTime())
                .ticketSaleStartDate(event.getSaleStartTime())
                .ticketSaleEndDate(event.getSaleEndTime())
                .categoryId(event.getCategory() != null ? event.getCategory().getId() : null)
                .categoryName(event.getCategory() != null ? event.getCategory().getName() : null)
                .eventApprovalStatus(
                        event.getEventApprovalStatus() != null ? event.getEventApprovalStatus().name() : "PENDING")
                .rejectionReason(event.getRejectionReason())
                .rejectionNotes(event.getRejectionNotes())
                .submittedAt(event.getCreatedAt() != null ? event.getCreatedAt().toString() : "Mới gửi")
                .isPrivate(event.getIsPrivate())
                .confirmationMessage(event.getConfirmationMessage())
                .enableCustomQuestions(event.getEnableCustomQuestions())
                .questionScope(event.getQuestionScope())
                .showtimes(showtimesDto)
                .tickets(ticketsObj)
                .customQuestions(customQuestionsObj)
                .primaryOrganizerId(org != null ? org.getId() : event.getPrimaryOrganizerId())
                .registerNewOrganizer(event.getRegisterNewOrganizer())
                .organizerName(event.getDraftOrganizerName())
                .organizerInfo(event.getDraftOrganizerInfo())
                .organizerLogo(event.getDraftOrganizerLogo())
                .organizerContact(event.getDraftOrganizerContact())
                .organizerApplicantId(event.getEventApprovalStatus() == com.haloticket.event_service.event.model.EventApprovalStatus.APPROVED
                        || event.getEventApprovalStatus() == com.haloticket.event_service.event.model.EventApprovalStatus.UPDATE_PENDING ? null : event.getCreatedBy())
                .organizer(organizerDto)
                .organizerSuspended(com.haloticket.event_service.organizer.service.OrganizerOperationalStatus.suspended(operatingOrganizer))
                .organizerSalesPaused(com.haloticket.event_service.organizer.service.OrganizerOperationalStatus.salesPaused(event, operatingOrganizer))
                .ticketsSync(ticketsUnavailable[0]
                        // không đọc được ticket-service: danh sách vé ở trên (nếu có) chỉ là bản chụp cục bộ, không phải dữ liệu đã lưu thật
                        ? TicketsSyncDto.builder().status("UNAVAILABLE").error("TICKET_SERVICE_UNAVAILABLE")
                                .syncedAt(event.getTicketsSyncedAt()).build()
                        : TicketsSyncDto.builder()
                                .status(event.getTicketsSyncStatus() != null ? event.getTicketsSyncStatus().name() : null)
                                .error(event.getTicketsSyncError()).syncedAt(event.getTicketsSyncedAt()).build())
                .staffAssignments(!includeMembers ? List.of() : staffAssignmentRepository.findByEventId(event.getId()).stream()
                        .map(a -> EventMemberResponse.builder()
                                .id(a.getId())
                                .name(a.getName())
                                .email(a.getEmail())
                                .role(a.getRole())
                                .status(a.getStatus().name())
                                .build())
                        .collect(Collectors.toList()))
                .build();
    }

    EventResponse toApprovalResponse(Event event) {
        EventResponse response = toEventResponseWithPayoutDraft(event);
        if (event.getModerationHistory() != null) {
            try {
                response.setModerationHistory(objectMapper.readValue(event.getModerationHistory(),
                        new com.fasterxml.jackson.core.type.TypeReference<List<EventResponse.ModerationDecision>>() {}));
            } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
                // The review form remains available for an event with malformed historic evidence.
            }
        }
        return response;
    }

    EventResponse toEventResponseWithPayoutDraft(Event event) {
        EventResponse response = toEventResponse(event);
        response.setClientDraftKey(event.getClientDraftKey());
        response.setDraftPayoutSynced(event.getDraftPayoutSynced());
        if (event.getDraftPayoutData() == null) return response;
        try {
            var data = objectMapper.readTree(event.getDraftPayoutData());
            response.setAccountHolder(data.path("accountHolder").asText(null));
            response.setAccountNumber(data.path("accountNumber").asText(null));
            response.setBankName(data.path("bankName").asText(null));
            response.setBankBranch(data.path("bankBranch").asText(null));
            response.setBusinessType(data.path("businessType").asText(null));
            response.setTaxName(data.path("taxName").asText(null));
            response.setTaxCode(data.path("taxCode").asText(null));
            response.setTaxAddress(data.path("taxAddress").asText(null));
        } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
            // The rest of the event remains available for editing.
        }
        return response;
    }

    /** Chuyển danh mục sang response; trạng thái trống được coi là {@code ACTIVE}. */
    EventCategoryResponse toCategoryResponse(EventCategory category) {
        if (category == null)
            return null;
        return EventCategoryResponse.builder()
                .id(category.getId())
                .name(category.getName())
                .description(category.getDescription())
                .status(category.getStatus() != null ? category.getStatus().name() : "ACTIVE")
                .slug(category.getSlug())
                .imageUrl(category.getImageUrl())
                .icon(category.getIcon())
                .sortOrder(category.getSortOrder())
                .build();
    }

    /**
     * Lấy danh sách loại vé của sự kiện từ ticket-service (ưu tiên danh sách đầy đủ, nếu rỗng thì lấy danh sách đang bán).
     * @param eventId id sự kiện
     * @param unavailable mảng một phần tử, được đặt true khi không gọi được ticket-service
     * @return danh sách vé hoặc null
     */
    private EventOrganizer resolveOrganizer(Event event) {
        String primaryId = event.getPrimaryOrganizerId();
        if (primaryId != null && !primaryId.isBlank()) {
            if (event.getOrganizers() != null) {
                for (EventOrganizer eo : event.getOrganizers()) {
                    if (eo != null && primaryId.equals(eo.getId())) {
                        return eo;
                    }
                }
            }
            if (eventOrganizerRepository != null) {
                EventOrganizer found = eventOrganizerRepository.findById(primaryId).orElse(null);
                if (found != null) {
                    return found;
                }
            }
        }
        if (event.getOrganizers() != null && !event.getOrganizers().isEmpty()) {
            return event.getOrganizers().get(0);
        }
        return null;
    }

    private Object fetchTicketsFromTicketService(String eventId, boolean[] unavailable) {
        if (eventId == null)
            return null;
        try {
            Object all = ticketServiceClient.getAllTicketTypesByEventId(eventId);
            if (all instanceof List<?> list && !list.isEmpty()) {
                return all;
            }
            return ticketServiceClient.getTicketTypesByEventId(eventId);
        } catch (Exception e) {
            unavailable[0] = true;
            return null;
        }
    }
}

