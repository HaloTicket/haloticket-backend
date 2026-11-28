package com.haloticket.event_service.blog.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/** Các bảng phân loại Blog (danh mục Blog độc lập với danh mục sự kiện). */
public final class BlogTaxonomy {
    private BlogTaxonomy() {}

    /** Danh mục Blog (blog_categories). */
    @Entity(name = "BlogCategory")
    @Table(name = "blog_categories", uniqueConstraints = {
            @UniqueConstraint(name = "uk_blog_categories_slug", columnNames = "slug"),
            @UniqueConstraint(name = "uk_blog_categories_name", columnNames = "name")})
    @Getter
    @Setter
    @NoArgsConstructor
    public static class Category {
        @Id
        @GeneratedValue(strategy = GenerationType.UUID)
        private String id;
        @Column(nullable = false, length = 100)
        private String name;
        @Column(nullable = false, length = 120)
        private String slug;
        @Column(length = 500)
        private String description;
        @Column(name = "display_order", nullable = false)
        private int displayOrder;
        @Column(name = "is_active", nullable = false)
        private boolean active = true;
        @Column(name = "created_at", updatable = false)
        private LocalDateTime createdAt;
        @Column(name = "updated_at")
        private LocalDateTime updatedAt;

        @PrePersist
        void onCreate() {
            createdAt = LocalDateTime.now();
            updatedAt = createdAt;
        }

        @PreUpdate
        void onUpdate() {
            updatedAt = LocalDateTime.now();
        }
    }

    /** Blog tag (blog_tags). */
    @Entity(name = "BlogTag")
    @Table(name = "blog_tags", uniqueConstraints = {
            @UniqueConstraint(name = "uk_blog_tags_slug", columnNames = "slug"),
            @UniqueConstraint(name = "uk_blog_tags_name", columnNames = "name")})
    @Getter
    @Setter
    @NoArgsConstructor
    public static class Tag {
        @Id
        @GeneratedValue(strategy = GenerationType.UUID)
        private String id;
        @Column(nullable = false, length = 60)
        private String name;
        @Column(nullable = false, length = 80)
        private String slug;
        @Column(name = "created_at", updatable = false)
        private LocalDateTime createdAt;
        @Column(name = "updated_at")
        private LocalDateTime updatedAt;

        @PrePersist
        void onCreate() {
            createdAt = LocalDateTime.now();
            updatedAt = createdAt;
        }

        @PreUpdate
        void onUpdate() {
            updatedAt = LocalDateTime.now();
        }
    }
}
