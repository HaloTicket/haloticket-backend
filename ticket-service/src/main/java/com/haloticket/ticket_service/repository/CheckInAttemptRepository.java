package com.haloticket.ticket_service.repository;

import com.haloticket.ticket_service.entity.CheckInAttempt;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

/** Kho lưu các lần quét check-in bị từ chối ({@code CheckInAttempt}) để đối soát và kiểm tra gian lận. */
@Repository
public interface CheckInAttemptRepository extends JpaRepository<CheckInAttempt, String> {
    @Query("SELECT t.eventId, COALESCE(t.showtimeId, tt.showtimeId), a.result, a.deviceInfo, COUNT(a) "
            + "FROM CheckInAttempt a LEFT JOIN a.ticket t LEFT JOIN t.ticketType tt "
            + "WHERE a.result <> com.haloticket.ticket_service.enums.CheckInAttemptResult.SUCCESS "
            + "AND a.attemptedAt >= :from AND a.attemptedAt < :to "
            + "GROUP BY t.eventId, COALESCE(t.showtimeId, tt.showtimeId), a.result, a.deviceInfo")
    List<Object[]> countFailedAttemptsInRange(@Param("from") LocalDateTime from, @Param("to") LocalDateTime to);

    @Query("SELECT a.attemptedAt, t.eventId, COALESCE(t.showtimeId, tt.showtimeId), a.result "
            + "FROM CheckInAttempt a LEFT JOIN a.ticket t LEFT JOIN t.ticketType tt "
            + "WHERE a.result <> com.haloticket.ticket_service.enums.CheckInAttemptResult.SUCCESS "
            + "AND a.attemptedAt >= :from AND a.attemptedAt < :to ORDER BY a.attemptedAt ASC")
    List<Object[]> findFailedAttemptEventsInRange(@Param("from") LocalDateTime from, @Param("to") LocalDateTime to);
}
