package com.haloticket.event_service.blog.repository;

import com.haloticket.event_service.blog.entity.BlogTaxonomy.Tag;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
/** Blog tags. */
public interface BlogTagRepository extends JpaRepository<Tag, String> {
    List<Tag> findAllByOrderByNameAsc();

    Optional<Tag> findBySlug(String slug);

    Optional<Tag> findByNameIgnoreCase(String name);
}
