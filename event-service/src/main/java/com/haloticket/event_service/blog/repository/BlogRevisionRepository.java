package com.haloticket.event_service.blog.repository;

import com.haloticket.event_service.blog.entity.BlogRevision;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/** Truy vấn các phiên bản nội dung bài viết Blog. */
public interface BlogRevisionRepository extends JpaRepository<BlogRevision, String>, JpaSpecificationExecutor<BlogRevision> {
    List<BlogRevision> findByPostIdOrderByVersionNumberDesc(String postId);

    @Query("select r.postId from BlogRevision r where r.id = :id")
    Optional<String> findPostIdById(@Param("id") String id);

    @Query("select coalesce(max(r.versionNumber), 0) from BlogRevision r where r.postId = :postId")
    int maxVersion(@Param("postId") String postId);

    @Modifying(flushAutomatically = true)
    @Query("update BlogRevision r set r.categoryId = null, r.version = r.version + 1 where r.categoryId = :id")
    void detachCategory(@Param("id") String id);

    @Modifying(flushAutomatically = true)
    @Query("""
            update BlogRevision r set r.version = r.version + 1
            where r.id in (select link.revisionId from BlogRevisionTag link where link.tagId = :id)
            """)
    void bumpVersionForTag(@Param("id") String id);

    boolean existsByCoverMediaId(String coverMediaId);

    List<BlogRevision> findByCoverMediaId(String coverMediaId);

    @Query(value = "select * from blog_post_revisions where cast(content_json as varchar) like concat('%', :mediaId, '%')", nativeQuery = true)
    List<BlogRevision> findByContentJsonContaining(@Param("mediaId") String mediaId);
}
