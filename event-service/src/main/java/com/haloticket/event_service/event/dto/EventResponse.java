package com.haloticket.event_service.event.dto;

import com.haloticket.event_service.member.dto.EventMemberResponse;
import com.haloticket.event_service.event.model.EventStatus;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;

/** Thông tin sự kiện trả về cho client: nội dung, thời gian, địa điểm, trạng thái duyệt, nhà tổ chức, nhân sự và tình trạng đồng bộ vé. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EventResponse {
    private String id;
    private String title;
    private String description;
    private String descriptionText;
    private String bannerUrl;
    private String thumbnailUrl;
    private String posterImage;
    private String locationName;
    private String address;
    private List<String> galleryImages;
    private String datesSummary;
    private Integer extraDaysCount;
    private Double minPrice;
    private EventStatus eventStatus;
    private String eventApprovalStatus;
    private boolean organizerSuspended;
    private boolean organizerSalesPaused;
    private String rejectionReason;
    private String rejectionNotes;
    private String submittedAt;
    private LocalDateTime startTime;
    private LocalDateTime endTime;
    private LocalDateTime ticketSaleStartDate;
    private LocalDateTime ticketSaleEndDate;
    private String categoryId;
    private String categoryName;
    private String locationType;
    private String city;
    private String ward;
    private Boolean isPrivate;
    private String confirmationMessage;
    private Boolean enableCustomQuestions;
    private String questionScope;
    private List<EventShowtimeDto> showtimes;
    private Object tickets;
    private Object customQuestions;
    private String accountHolder;
    private String accountNumber;
    private String bankName;
    private String bankBranch;
    private String businessType;
    private String taxName;
    private String taxAddress;
    private String taxCode;
    private String primaryOrganizerId;
    private Boolean registerNewOrganizer;
    private String organizerName;
    private String organizerInfo;
    private String organizerLogo;
    private String organizerContact;
    private String organizerApplicantId;
    private String clientDraftKey;
    private Boolean draftPayoutSynced;
    private OrganizerDto organizer;
    private List<EventMemberResponse> staffAssignments;
    private List<String> managementPermissions;
    private List<ModerationDecision> moderationHistory;

    public record ModerationDecision(String action, String fromStatus, String actor, String decidedAt,
                                     String reason, String notes) {}
    private TicketsSyncDto ticketsSync;
}
