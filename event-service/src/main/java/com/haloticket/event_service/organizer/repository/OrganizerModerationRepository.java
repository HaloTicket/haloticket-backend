package com.haloticket.event_service.organizer.repository;

import com.haloticket.event_service.organizer.entity.OrganizerModerationEntry;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface OrganizerModerationRepository extends JpaRepository<OrganizerModerationEntry, String> {
    List<OrganizerModerationEntry> findByOrganizerIdOrderByCreatedAtDescIdDesc(String organizerId);
}
