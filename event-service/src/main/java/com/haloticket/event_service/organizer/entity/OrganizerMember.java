package com.haloticket.event_service.organizer.entity;

import com.haloticket.event_service.organizer.model.OrganizerMemberRole;
import com.haloticket.event_service.organizer.model.OrganizerMembershipStatus;
import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/** Thành viên thuộc Ban tổ chức (bảng {@code organizer_members}), tách biệt hoàn toàn với phân công cấp sự kiện. */
@Entity
@Table(name = "organizer_members",
        uniqueConstraints = @UniqueConstraint(name = "uk_organizer_members_org_user", columnNames = {"organizer_id", "user_id"}),
        indexes = {
                @Index(name = "idx_organizer_members_org", columnList = "organizer_id"),
                @Index(name = "idx_organizer_members_user", columnList = "user_id"),
                @Index(name = "idx_organizer_members_user_status", columnList = "user_id, membership_status")
        })
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class OrganizerMember {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    @Column(name = "organizer_id", nullable = false)
    private String organizerId;

    @Column(name = "user_id", nullable = false)
    private String userId;

    @Enumerated(EnumType.STRING)
    @Column(name = "role", nullable = false, length = 32)
    private OrganizerMemberRole role;

    @Enumerated(EnumType.STRING)
    @Column(name = "membership_status", nullable = false, length = 32)
    private OrganizerMembershipStatus membershipStatus;

    @Column(name = "invited_by")
    private String invitedBy;

    @Column(name = "invitation_id", length = 36, unique = true)
    private String invitationId;

    @Column(name = "invitation_email")
    private String invitationEmail;

    @Column(name = "invitation_sent_at")
    private LocalDateTime invitationSentAt;

    @Column(name = "invitation_expires_at")
    private LocalDateTime invitationExpiresAt;

    @Column(name = "invitation_status", length = 16)
    private String invitationStatus;

    @Column(name = "invitation_message", length = 500)
    private String invitationMessage;

    @Column(name = "joined_at")
    private LocalDateTime joinedAt;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    /** Trước khi lưu lần đầu: đặt thời điểm tạo, cập nhật, mặc định trạng thái ACTIVE và joinedAt nếu đang ACTIVE. */
    @PrePersist
    protected void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        this.createdAt = now;
        this.updatedAt = now;
        if (this.membershipStatus == null) {
            this.membershipStatus = OrganizerMembershipStatus.ACTIVE;
        }
        if (this.membershipStatus == OrganizerMembershipStatus.ACTIVE && this.joinedAt == null) {
            this.joinedAt = now;
        }
    }

    /** Trước mỗi lần cập nhật: làm mới thời điểm cập nhật. */
    @PreUpdate
    protected void onUpdate() {
        this.updatedAt = LocalDateTime.now();
    }
}
