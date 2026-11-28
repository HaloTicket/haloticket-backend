package com.haloticket.event_service.blog.service;

import com.haloticket.event_service.blog.entity.BlogTaxonomy.Category;
import com.haloticket.event_service.blog.repository.BlogCategoryRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Khởi tạo 6 danh mục Blog mặc định một lần duy nhất khi bảng còn trống; sau đó Admin toàn quyền quản trị.
 * Tắt bằng {@code blog.seed-default-categories=false}.
 */
@Component
@RequiredArgsConstructor
@Slf4j
@ConditionalOnProperty(name = "blog.seed-default-categories", havingValue = "true", matchIfMissing = true)
public class BlogCategorySeeder implements CommandLineRunner {
    private static final List<String> DEFAULTS = List.of("Tin tức", "Âm nhạc", "Giải trí", "Cẩm nang", "Hội thảo & Workshop", "Văn hóa & Nghệ thuật");

    private final BlogCategoryRepository categories;

    @Override
    public void run(String... args) {
        try {
            if (categories.count() > 0) return;
            for (int i = 0; i < DEFAULTS.size(); i++) {
                Category category = new Category();
                category.setName(DEFAULTS.get(i));
                category.setSlug(BlogSlugs.slugify(DEFAULTS.get(i)));
                category.setDisplayOrder(i + 1);
                categories.save(category);
            }
            log.info("Seeded {} default blog categories", DEFAULTS.size());
        } catch (Exception e) {
            log.warn("Blog category seeding skipped: {}", e.getMessage());
        }
    }
}
