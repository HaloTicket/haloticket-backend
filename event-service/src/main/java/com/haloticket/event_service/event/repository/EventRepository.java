package com.haloticket.event_service.event.repository;

import com.haloticket.event_service.event.dto.PayoutEventMetadata;

import com.haloticket.event_service.event.entity.Event;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.Lock;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.stereotype.Repository;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import com.haloticket.event_service.member.model.StaffAssignmentStatus;

/** Truy vấn bảng sự kiện {@code Event}. */
@Repository
public interface EventRepository extends JpaRepository<Event, String>, JpaSpecificationExecutor<Event> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from Event e where e.id = :id")
    Optional<Event> findByIdForUpdate(@Param("id") String id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from Event e where e.createdBy = :userId and e.clientDraftKey = :draftKey")
    Optional<Event> findDraftForUpdate(@Param("userId") String userId, @Param("draftKey") String draftKey);

    @Query("select count(s) > 0 from EventShowtime s where s.event.id = :eventId and s.id = :showtimeId")
    boolean hasNotificationShowtime(@Param("eventId") String eventId, @Param("showtimeId") String showtimeId);

    /**
     * Các sự kiện công khai: đã duyệt ({@code APPROVED} hoặc {@code LIVE}) và không riêng tư. Bản nháp, chờ duyệt, bị từ chối và sự kiện
     * riêng tư không bao giờ nằm trong danh sách công khai.
     */
    @Query("SELECT e FROM Event e WHERE e.eventStatus IN (com.haloticket.event_service.event.model.EventStatus.APPROVED, com.haloticket.event_service.event.model.EventStatus.LIVE) "
            + "AND (e.isPrivate IS NULL OR e.isPrivate = false)")
    List<Event> findPublicEvents();

    @Query("select distinct e from Event e left join fetch e.showtimes where e.eventStatus in " +
           "(com.haloticket.event_service.event.model.EventStatus.APPROVED, com.haloticket.event_service.event.model.EventStatus.LIVE) " +
           "and (e.isPrivate is null or e.isPrivate = false) and (e.endTime is null or e.endTime > :now)")
    List<Event> findSaleCandidates(@Param("now") java.time.LocalDateTime now);

    /** Tìm kiếm có phân trang theo đặc tả; nạp sẵn danh mục để dựng kết quả không phát sinh truy vấn thừa cho từng dòng. */
    @Override
    @EntityGraph(attributePaths = "category")
    Page<Event> findAll(Specification<Event> spec, Pageable pageable);

    /** Nạp toàn bộ sự kiện kèm danh mục và nhà tổ chức trong một truy vấn, dùng cho báo cáo của admin. */
    @Query("SELECT DISTINCT e FROM Event e LEFT JOIN FETCH e.category LEFT JOIN FETCH e.organizers")
    List<Event> findAllForAdminReport();

    /**
     * Lấy các sự kiện mà người dùng có phân công ở trạng thái cho trước.
     * @param userId id người dùng
     * @param status trạng thái phân công cần lọc
     */
    @Query("SELECT DISTINCT e FROM Event e JOIN e.staffAssignments sa WHERE sa.userId = :userId AND sa.status = :status")
    List<Event> findEventsOfStaff(@Param("userId") String userId, @Param("status") StaffAssignmentStatus status);

    /** Các sự kiện mà người dùng có phân công {@code ACTIVE} với bất kỳ vai trò nào (gồm cả nhân viên check-in vì họ cần thấy sự kiện trong danh sách). */
    default List<Event> findMyEvents(String userId) {
        return findManagedOrDraftEvents(userId);
    }

    @Query("""
            select distinct e from Event e
            where e.draftDeletedAt is null and ((e.registerNewOrganizer = true and e.createdBy = :userId)
               or exists (select a.id from StaffAssignment a where a.event = e and a.userId = :userId and a.status = 'ACTIVE'
                   and (a.organizerScopeId is null or (a.organizerScopeId = e.primaryOrganizerId and exists (
                       select m.id from OrganizerMember m join EventOrganizer o on o.id = m.organizerId
                       where m.organizerId = a.organizerScopeId and m.userId = :userId and m.membershipStatus = 'ACTIVE'
                         and (o.status is null or o.status <> 'REVOKED')))))
               or exists (select m.id from OrganizerMember m join EventOrganizer o on o.id = m.organizerId
                   where m.organizerId = e.primaryOrganizerId and m.userId = :userId
                     and m.membershipStatus = 'ACTIVE' and m.role in ('OWNER','ADMIN','MANAGER')
                     and (o.status is null or o.status <> 'REVOKED')))
            """)
    List<Event> findManagedOrDraftEvents(@Param("userId") String userId);

    /** Nạp các sự kiện theo danh sách id kèm hồ sơ nhà tổ chức để phân giải tên/hồ sơ BTC cho Blog. */
    @Query("SELECT DISTINCT e FROM Event e LEFT JOIN FETCH e.organizers WHERE e.id IN :ids")
    List<Event> findByIdInWithOrganizers(@Param("ids") Collection<String> ids);

    /** Chỉ lấy nhãn cần cho đối soát, không dựng nội dung sự kiện hoặc truy vấn dịch vụ vé. */
    @Query("""
            SELECT DISTINCT new com.haloticket.event_service.event.dto.PayoutEventMetadata(
                e.id, e.title, COALESCE(o.userId, legacy.userId), COALESCE(o.name, legacy.name))
            FROM Event e
            LEFT JOIN EventOrganizer o ON o.id = e.primaryOrganizerId
            LEFT JOIN e.organizers legacy ON o.id IS NULL
            WHERE e.id IN :ids AND e.draftDeletedAt IS NULL
            """)
    List<PayoutEventMetadata> findPayoutMetadata(@Param("ids") Collection<String> ids);

    /** Các sự kiện có khóa BTC chính là {@code primaryOrganizerId}. */
    List<Event> findByPrimaryOrganizerId(String primaryOrganizerId);

    /** Đếm số sự kiện có khóa BTC chính là {@code primaryOrganizerId}. */
    long countByPrimaryOrganizerId(String primaryOrganizerId);

    /** Lấy mọi sự kiện thuộc về một BTC (qua khóa chính hoặc liên kết kế thừa). */
    @Query("SELECT DISTINCT e FROM Event e LEFT JOIN e.organizers o WHERE e.primaryOrganizerId = :orgId OR o.id = :orgId")
    List<Event> findByOrganizerReference(@Param("orgId") String orgId);

    @Query("""
            select count(distinct e.id) from Event e left join e.organizers legacy
            where e.draftDeletedAt is null and (e.primaryOrganizerId = :orgId or
              (e.primaryOrganizerId is null and legacy.id = :orgId and size(e.organizers) = 1))
            """)
    long countByOwningOrganizer(@Param("orgId") String orgId);

    /** Lấy các sự kiện công khai của một BTC, sắp xếp theo thời gian bắt đầu giảm dần. */
    @Query("SELECT DISTINCT e FROM Event e LEFT JOIN e.organizers o "
            + "WHERE (e.primaryOrganizerId = :orgId OR o.id = :orgId) "
            + "AND e.eventStatus IN (com.haloticket.event_service.event.model.EventStatus.APPROVED, "
            + "com.haloticket.event_service.event.model.EventStatus.LIVE, com.haloticket.event_service.event.model.EventStatus.COMPLETED) "
            + "AND (e.isPrivate IS NULL OR e.isPrivate = false) "
            + "ORDER BY e.startTime DESC")
    List<Event> findPublicEventsByOrganizer(@Param("orgId") String orgId);

    /** Lấy danh sách ID sự kiện thuộc tập BTC (qua khóa chính hoặc liên kết kế thừa). */
    @Query("""
            SELECT DISTINCT e.id FROM Event e LEFT JOIN e.organizers o
            WHERE e.draftDeletedAt IS NULL
              AND (e.primaryOrganizerId IN :orgIds
                   OR (e.primaryOrganizerId IS NULL AND size(e.organizers) = 1 AND o.id IN :orgIds))
            """)
    List<String> findEventIdsByOrganizerIds(@Param("orgIds") Collection<String> orgIds);

    @Query("""
            select distinct e from Event e left join fetch e.showtimes
            where (e.primaryOrganizerId in :organizerIds
                   or exists (select o.id from Event related join related.organizers o
                       where related.id = e.id and o.id in :organizerIds))
              and e.eventStatus in ('APPROVED', 'LIVE')
              and (e.isPrivate is null or e.isPrivate = false)
              and (e.endTime is null or e.endTime > :now)
              and coalesce(e.saleStartTime, (select min(s.saleStartTime) from EventShowtime s where s.event = e))
                  between :now and :until
            """)
    List<Event> findUpcomingFollowerSales(@Param("organizerIds") Collection<String> organizerIds,
                                        @Param("now") LocalDateTime now, @Param("until") LocalDateTime until);

    /**
     * ID các sự kiện ứng viên đã kết thúc hoàn toàn (kể cả mọi suất diễn) trong cửa sổ lookback,
     * phân trang theo con trỏ keyset {@code e.id > :afterEventId} để tránh bỏ sót hoặc lặp lại trang đầu.
     */
    @Query("""
            select e.id from Event e
            where e.eventStatus in (
                com.haloticket.event_service.event.model.EventStatus.APPROVED,
                com.haloticket.event_service.event.model.EventStatus.LIVE,
                com.haloticket.event_service.event.model.EventStatus.COMPLETED
            )
            and not exists (
                select s.id from EventShowtime s
                where s.event = e and s.endTime is not null and s.endTime > :now
            )
            and (e.endTime is null or e.endTime <= :now)
            and (
                (e.endTime is not null and e.endTime >= :windowStart)
                or exists (
                    select s2.id from EventShowtime s2
                    where s2.event = e and s2.endTime is not null and s2.endTime >= :windowStart and s2.endTime <= :now
                )
            )
            and e.id > :afterEventId
            order by e.id asc
            """)
    List<String> findCompletedCandidateEventIds(
            @Param("windowStart") LocalDateTime windowStart,
            @Param("now") LocalDateTime now,
            @Param("afterEventId") String afterEventId,
            Pageable pageable);

    /** Nạp các sự kiện theo danh sách id kèm suất diễn để kiểm tra thời điểm kết thúc thực tế. */
    @Query("select distinct e from Event e left join fetch e.showtimes where e.id in :ids")
    List<Event> findByIdInWithShowtimes(@Param("ids") Collection<String> ids);
}
