package com.haloticket.event_service.venue.repository;

import com.haloticket.event_service.venue.entity.Venue;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/** Truy vấn địa điểm tổ chức {@code Venue}. */
@Repository
public interface VenueRepository extends JpaRepository<Venue, Long> {
    /** Tìm địa điểm theo đúng tên, không phân biệt hoa thường. */
    Optional<Venue> findByNameIgnoreCase(String name);

    interface EventCount {
        Long getVenueId();
        long getEventCount();
    }

    /**
     * Event lưu tên địa điểm, không có khóa ngoại đến Venue. Dùng tên chính xác đã chuẩn hóa,
     * dùng thành phố để phân biệt địa điểm trùng tên và giới hạn địa điểm riêng theo BTC.
     */
    @Query("""
            select v.id as venueId, count(e.id) as eventCount
            from Venue v
            left join Event e on lower(trim(e.locationName)) = lower(trim(v.name))
                and trim(v.name) <> ''
                and (lower(trim(v.city)) = lower(trim(e.city)) and trim(v.city) <> ''
                    or not exists (
                        select other.id from Venue other
                        where other.id <> v.id and lower(trim(other.name)) = lower(trim(v.name))
                    ))
                and (v.isPublic is null or v.isPublic = true or e.primaryOrganizerId = v.organizerId)
                and e.draftDeletedAt is null
                and (e.eventStatus is null or e.eventStatus <> com.haloticket.event_service.event.model.EventStatus.DRAFT)
                and (e.eventApprovalStatus is null or e.eventApprovalStatus <> com.haloticket.event_service.event.model.EventApprovalStatus.DRAFT)
            where v.id in :ids
            group by v.id
            """)
    List<EventCount> countCurrentEvents(@Param("ids") Collection<Long> ids);
}
