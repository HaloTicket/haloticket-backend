package com.haloticket.event_service.blog.repository;

import com.haloticket.event_service.blog.entity.BlogNotificationOutbox;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;

/** Truy vấn bảng hộp thư đi thông báo Blog. */
public interface BlogNotificationOutboxRepository extends JpaRepository<BlogNotificationOutbox, String> {

    boolean existsByEventKey(String eventKey);

    /**
     * Khóa tối đa một lô bản ghi {@code PENDING} đã đến hạn phát, bỏ qua dòng đang bị tiến trình khác khóa ({@code SKIP LOCKED}).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2"))
    @Query("select o from BlogNotificationOutbox o where o.status = 'PENDING' and o.nextAttemptAt <= :now order by o.createdAt asc")
    List<BlogNotificationOutbox> lockDue(@Param("now") Instant now, Pageable pageable);
}
