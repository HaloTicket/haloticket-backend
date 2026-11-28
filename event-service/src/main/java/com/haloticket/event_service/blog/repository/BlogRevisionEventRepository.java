package com.haloticket.event_service.blog.repository;

import com.haloticket.event_service.blog.entity.BlogRevisionLinks.RevisionEvent;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
/** Revision to event links. */
public interface BlogRevisionEventRepository extends JpaRepository<RevisionEvent, String> {
    List<RevisionEvent> findByRevisionIdInOrderByDisplayOrderAsc(Collection<String> revisionIds);

    void deleteByRevisionId(String revisionId);
}
