package com.haloticket.event_service.event.repository;

import com.haloticket.event_service.event.entity.EventOrganizer;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/** Truy vấn hồ sơ nhà tổ chức sự kiện {@code EventOrganizer}. */
@Repository
public interface EventOrganizerRepository extends JpaRepository<EventOrganizer, String> {
    /** Lấy hồ sơ nhà tổ chức tạo gần nhất của một người dùng. */
    Optional<EventOrganizer> findFirstByUserIdOrderByCreatedAtDesc(String userId);
    /** Lấy toàn bộ hồ sơ nhà tổ chức của một người dùng, mới nhất trước. */
    List<EventOrganizer> findByUserIdOrderByCreatedAtDesc(String userId);
    /** Tìm nhà tổ chức theo đúng tên. */
    Optional<EventOrganizer> findByName(String name);
}
