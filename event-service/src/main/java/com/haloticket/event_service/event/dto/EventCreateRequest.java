package com.haloticket.event_service.event.dto;

import lombok.Data;
import java.time.LocalDateTime;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonFormat;

/** Dữ liệu tạo hoặc cập nhật sự kiện do nhà tổ chức gửi: thông tin chung, nhà tổ chức, lịch diễn, vé, cài đặt và thông tin thanh toán, thuế. */
@Data
public class EventCreateRequest {
    private String clientDraftKey;
    private String eventId; // mã của sự kiện nháp đã có cần cập nhật
    private String status; // "DRAFT" | "PENDING"
    private String title;
    private String categoryName;
    private String categoryId;
    private String locationType; // hình thức tổ chức: "offline" | "online"
    private String locationName;
    private String city;
    private String ward;
    private String address;
    private String thumbnailUrl; // poster 3:4
    private String bannerUrl; // banner 16:9
    private String description;
    private List<String> galleryImages; // danh sách URL ảnh trong thư viện của sự kiện

    // thông tin nhà tổ chức
    private String organizerId;
    private Boolean registerNewOrganizer;
    private String organizerContact;
    private String userId;
    private String organizerName;
    private String organizerInfo;
    private String organizerLogo;

    // lịch diễn
    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm[:ss]")
    private LocalDateTime startTime;
    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm[:ss]")
    private LocalDateTime endTime;

    // showtimes
    private List<EventShowtimeRequest> showtimes;

    // danh sách vé (cách cũ)
    private List<TicketCreateRequest> tickets;

    // settings
    private Boolean isPrivate;
    private String confirmationMessage;
    private Boolean enableCustomQuestions;
    private String questionScope;
    private List<CustomQuestionRequest> customQuestions;

    // thanh toán và thuế
    private String accountHolder;
    private String accountNumber;
    private String bankName;
    private String bankBranch;
    private String businessType;
    private String taxName;
    private String taxCode;
    private String taxAddress;

    /** Một suất diễn trong yêu cầu tạo sự kiện, kèm thời gian mở bán và các loại vé của suất đó. */
    @Data
    public static class EventShowtimeRequest {
        private String id;
        private String name;
        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm[:ss]")
        private LocalDateTime startTime;
        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm[:ss]")
        private LocalDateTime endTime;
        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm[:ss]")
        private LocalDateTime saleStartTime;
        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm[:ss]")
        private LocalDateTime saleEndTime;
        private List<TicketCreateRequest> tickets;
    }

    /** Một loại vé trong yêu cầu tạo sự kiện; các trường lạ trong JSON bị bỏ qua. */
    @Data
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public static class TicketCreateRequest {
        private String id;
        private String showtimeId;
        private String name;
        private Double price;
        private Boolean isFree;
        private Integer initialQuantity;
        private Integer totalQuantity;
        private Integer minPerOrder;
        private Integer maxPerOrder;
        private String description;
    }

    /** Một câu hỏi tùy chỉnh mà người mua phải hoặc có thể trả lời khi đặt vé. */
    @Data
    public static class CustomQuestionRequest {
        private String id;
        private String title;
        private String description;
        private String type;
        private Boolean isRequired;
        private List<String> options;
    }
}
