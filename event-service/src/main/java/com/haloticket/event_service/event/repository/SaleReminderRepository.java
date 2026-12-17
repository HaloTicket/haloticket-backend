package com.haloticket.event_service.event.repository;

import com.haloticket.event_service.event.entity.SaleReminder;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.*;
import org.springframework.data.jpa.repository.*;
import org.springframework.transaction.annotation.Transactional;

public interface SaleReminderRepository extends JpaRepository<SaleReminder,String> {
    @Transactional
    @Modifying
    @Query(value = """
        insert into sale_reminders (id, event_id, user_id, opens_at, check_at, warned)
        values (?1, ?2, ?3, ?4, ?5, false) on conflict do nothing
        """, nativeQuery = true)
    void subscribe(String id, String eventId, String userId, Instant opensAt, Instant checkAt);

    List<SaleReminder> findTop200ByCheckAtLessThanEqualOrderByCheckAtAsc(Instant now);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<SaleReminder> findOneById(String id);
}
