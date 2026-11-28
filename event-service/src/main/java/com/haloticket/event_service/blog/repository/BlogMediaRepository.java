package com.haloticket.event_service.blog.repository;

import com.haloticket.event_service.blog.entity.BlogAuxiliary.Media;
import com.haloticket.event_service.blog.model.BlogModel.MediaStatus;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDateTime;
import java.util.List;

/** Truy vấn metadata hình ảnh Blog. */
public interface BlogMediaRepository extends JpaRepository<Media, String> {
    List<Media> findByStatusAndCreatedAtBefore(MediaStatus status, LocalDateTime cutoff);
}
