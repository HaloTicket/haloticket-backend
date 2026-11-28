package com.haloticket.event_service.blog.repository;

import com.haloticket.event_service.blog.entity.BlogTaxonomy.Category;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

import java.util.List;
import java.util.Optional;
/** Blog categories. */
public interface BlogCategoryRepository extends JpaRepository<Category, String> {
    List<Category> findByActiveTrueOrderByDisplayOrderAscNameAsc();

    List<Category> findAllByOrderByDisplayOrderAscNameAsc();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    List<Category> findAllByOrderByIdAsc();

    Optional<Category> findBySlug(String slug);

    Optional<Category> findByNameIgnoreCase(String name);
}
