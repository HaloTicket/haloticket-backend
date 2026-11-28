package com.haloticket.event_service.blog.repository;

import com.haloticket.event_service.blog.entity.BlogRevisionLinks.RevisionTag;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
/** Revision to tag links. */
public interface BlogRevisionTagRepository extends JpaRepository<RevisionTag, String> {
    List<RevisionTag> findByRevisionIdIn(Collection<String> revisionIds);

    List<RevisionTag> findByRevisionId(String revisionId);

    void deleteByRevisionId(String revisionId);

    @Modifying
    @Query("delete from BlogRevisionTag link where link.tagId = :id")
    void detachTag(@Param("id") String id);
}
