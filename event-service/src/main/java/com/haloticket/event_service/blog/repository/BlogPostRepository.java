package com.haloticket.event_service.blog.repository;

import com.haloticket.event_service.blog.entity.BlogPost;
import com.haloticket.event_service.blog.model.BlogModel.PostStatus;
import com.haloticket.event_service.member.model.StaffAssignmentStatus;
import com.haloticket.event_service.member.model.StaffRole;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * Truy vấn bài viết Blog. {@link #findByIdForUpdate} khóa dòng bi quan để mọi chuyển trạng thái diễn ra tuần tự.
 */
public interface BlogPostRepository extends JpaRepository<BlogPost, String>, JpaSpecificationExecutor<BlogPost> {

    /** Cổng kiểm tra hiển thị công khai gọn nhẹ từ DB để ngăn trả về bài đã gỡ khỏi cache Redis. */
    interface PublishedGate {
        String getId();
        String getPublishedRevisionId();
        long getViewCount();
    }

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from BlogPost p where p.id = :id")
    Optional<BlogPost> findByIdForUpdate(@Param("id") String id);

    interface CategoryPostCount {
        String getCategoryId();
        long getPostCount();
    }

    @Query("select r.categoryId as categoryId, count(p) as postCount from BlogPost p "
            + "join BlogRevision r on r.id = p.latestRevisionId "
            + "where p.deletedAt is null and r.categoryId is not null group by r.categoryId")
    List<CategoryPostCount> countByLatestCategory();

    Optional<BlogPost> findBySlug(String slug);

    boolean existsBySlug(String slug);

    List<BlogPost> findByStatusAndDeletedAtIsNullAndPublishedRevisionIdIsNotNull(PostStatus status);

    @Query("""
            select p from BlogPost p where p.organizerProfileId in :organizerIds and p.status = 'PUBLISHED'
              and p.deletedAt is null and p.publishedRevisionId is not null and p.publishedAt between :since and :now
            """)
    List<BlogPost> findRecentFollowerPosts(@Param("organizerIds") Collection<String> organizerIds,
                                          @Param("since") LocalDateTime since, @Param("now") LocalDateTime now);

    @Query("select p.id as id, p.publishedRevisionId as publishedRevisionId, p.viewCount as viewCount "
            + "from BlogPost p where p.slug = :slug and p.status = 'PUBLISHED' and p.deletedAt is null and p.publishedRevisionId is not null")
    Optional<PublishedGate> findPublishedGateBySlug(@Param("slug") String slug);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update BlogPost p set p.viewCount = p.viewCount + 1 "
            + "where p.id = :id and p.status = 'PUBLISHED' and p.deletedAt is null")
    int incrementViewCount(@Param("id") String id);

    @Query("select p.viewCount from BlogPost p where p.id = :id")
    Optional<Long> findViewCountById(@Param("id") String id);

    /** Các sự kiện mà người dùng đang giữ vai trò có quyền BLOG_MANAGE (chỉ bản ghi phân công đang hoạt động). */
    @Query("select a.event.id from StaffAssignment a where a.userId = :userId and a.status = :status and a.role in :roles")
    List<String> manageableEventIds(@Param("userId") String userId, @Param("status") StaffAssignmentStatus status,
                                    @Param("roles") Collection<StaffRole> roles);

    @Query("select coalesce(max(p.featuredOrder), 0) from BlogPost p where p.featured = true")
    int maxFeaturedOrder();

    Page<BlogPost> findByStatusAndOrganizerProfileIdAndDeletedAtIsNullAndPublishedRevisionIdIsNotNullOrderByPublishedAtDescIdDesc(
            PostStatus status, String organizerProfileId, Pageable pageable);

    @Query("SELECT p FROM BlogPost p WHERE p.status = :status AND p.deletedAt IS NULL "
            + "AND p.publishedRevisionId IS NOT NULL "
            + "AND (p.organizerProfileId = :profileId OR (p.organizerProfileId IS NULL AND p.organizerId = :legacyUserId)) "
            + "ORDER BY p.publishedAt DESC, p.id DESC")
    Page<BlogPost> findPublishedForUnambiguousOrganizer(
            @Param("status") PostStatus status,
            @Param("profileId") String profileId,
            @Param("legacyUserId") String legacyUserId,
            Pageable pageable);
}
