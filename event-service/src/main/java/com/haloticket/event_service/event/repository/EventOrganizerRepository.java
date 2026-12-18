package com.haloticket.event_service.event.repository;

import com.haloticket.event_service.event.entity.EventOrganizer;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.repository.query.Param;
import jakarta.persistence.LockModeType;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/** Truy vấn hồ sơ nhà tổ chức sự kiện {@code EventOrganizer}. */
@Repository
public interface EventOrganizerRepository extends JpaRepository<EventOrganizer, String> {
    @Query("select o from EventOrganizer o where (o.profileKind is null or o.profileKind <> 'ARTIST') "
            + "and (o.status is null or o.status <> 'REVOKED') order by o.createdAt desc, o.id")
    List<EventOrganizer> findForAdministration();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from EventOrganizer o where o.id = :id")
    Optional<EventOrganizer> findByIdForUpdate(@Param("id") String id);

    /** Lấy hồ sơ nhà tổ chức tạo gần nhất của một người dùng. */
    Optional<EventOrganizer> findFirstByUserIdOrderByCreatedAtDesc(String userId);
    /** Lấy toàn bộ hồ sơ nhà tổ chức của một người dùng, mới nhất trước. */
    List<EventOrganizer> findByUserIdOrderByCreatedAtDesc(String userId);
    /** Tìm nhà tổ chức theo đúng tên. */
    Optional<EventOrganizer> findByName(String name);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from EventOrganizer o where lower(trim(o.name)) = :name "
            + "and (o.status is null or o.status <> 'REVOKED')")
    List<EventOrganizer> findByNameForApproval(@Param("name") String name);

    /** Tìm nhà tổ chức theo slug công khai. */
    Optional<EventOrganizer> findBySlug(String slug);
    /** Kiểm tra slug đã tồn tại hay chưa. */
    boolean existsBySlug(String slug);
    /** Nạp nhiều hồ sơ nhà tổ chức theo danh sách id. */
    List<EventOrganizer> findByIdIn(Collection<String> ids);

    @Query("""
            select o from EventOrganizer o
            where (o.status is null or o.status <> 'REVOKED') and o.name is not null and trim(o.name) <> ''
              and (exists (select e.id from Event e left join e.organizers legacy
                    where (e.primaryOrganizerId = o.id or legacy.id = o.id)
                      and e.eventStatus in ('APPROVED', 'LIVE', 'COMPLETED') and (e.isPrivate is null or e.isPrivate = false))
                or exists (select p.id from BlogPost p where p.organizerProfileId = o.id and p.status = 'PUBLISHED'
                    and p.deletedAt is null and p.publishedRevisionId is not null))
            order by case when o.profileKind = 'ARTIST' then 0 else 1 end, o.name, o.id
            """)
    List<EventOrganizer> findPublicDirectory(Pageable pageable);
}
