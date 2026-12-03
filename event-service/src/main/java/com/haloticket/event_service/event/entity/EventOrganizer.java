package com.haloticket.event_service.event.entity;

import com.haloticket.event_service.event.model.EventOrganizerRole;
import com.haloticket.event_service.event.model.EventOrganizerStatus;
import com.haloticket.event_service.organizer.model.OrganizerVerificationStatus;
import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

/** Thực thể hồ sơ nhà tổ chức (bảng {@code event_organizers}), gắn với một người dùng của user-service và liên kết nhiều-nhiều với sự kiện. */
@Entity
@Table(name = "event_organizers")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class EventOrganizer {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    @Column(name = "user_id", nullable = false)
    private String userId;

    private String name;

    @Column(name = "registration_name_key", length = 160, unique = true)
    private String registrationNameKey;

    @Column(name = "profile_kind", length = 16)
    private String profileKind;

    public String publicProfileKind() {
        return "ARTIST".equals(profileKind) ? "ARTIST" : "ORGANIZER";
    }

    @Column(name = "slug", length = 180, unique = true)
    private String slug;

    @Column(name = "avatar_url", columnDefinition = "TEXT")
    private String avatarUrl;

    @Column(name = "cover_image", columnDefinition = "TEXT")
    private String coverImage;

    @Column(columnDefinition = "TEXT")
    private String description;

    @Column(name = "contact_information", columnDefinition = "TEXT")
    private String contactInformation;

    @Enumerated(EnumType.STRING)
    @Column(name = "verification_status", length = 32)
    private OrganizerVerificationStatus verificationStatus;

    @Enumerated(EnumType.STRING)
    private EventOrganizerRole role;

    @Enumerated(EnumType.STRING)
    private EventOrganizerStatus status;

    @Column(name = "last_suspended_at")
    private Instant lastSuspendedAt;

    @ManyToMany(mappedBy = "organizers")
    private List<Event> events;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    /** Trước khi lưu lần đầu: đặt thời điểm tạo và cập nhật; trạng thái mặc định là {@code ACTIVE} và xác minh mặc định là {@code UNVERIFIED}. */
    @PrePersist
    protected void onCreate() {
        this.createdAt = LocalDateTime.now();
        this.updatedAt = LocalDateTime.now();
        if (this.status == null) this.status = EventOrganizerStatus.ACTIVE;
        if (this.verificationStatus == null) this.verificationStatus = OrganizerVerificationStatus.UNVERIFIED;
    }

    /** Trước mỗi lần cập nhật: làm mới thời điểm cập nhật. */
    @PreUpdate
    protected void onUpdate() {
        this.updatedAt = LocalDateTime.now();
    }
}
