package com.haloticket.event_service.blog.service;

import com.haloticket.event_service.shared.text.VietnameseText;

import java.util.UUID;

/** Slug generation. Slugs are generated once at creation and never change, so public links stay stable across title edits. */
public final class BlogSlugs {
    private static final int MAX = 80;

    private BlogSlugs() {}

    public static String slugify(String text) {
        String folded = VietnameseText.fold(text).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        if (folded.length() > MAX) folded = folded.substring(0, MAX).replaceAll("-+$", "");
        return folded.isEmpty() ? "post-" + UUID.randomUUID().toString().substring(0, 8) : folded;
    }
}
