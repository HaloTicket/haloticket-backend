package com.haloticket.event_service.organizer.service;

import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.shared.text.VietnameseText;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Tạo slug duy nhất cho hồ sơ Ban tổ chức (chuẩn hóa tiếng Việt, chỉ giữ {@code a-z0-9-}). */
@Component
@RequiredArgsConstructor
public class OrganizerSlugger {

    private static final int MAX_LENGTH = 120;

    private final EventOrganizerRepository organizerRepository;

    public String slugify(String rawName) {
        String folded = VietnameseText.fold(rawName)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        if (folded.length() > MAX_LENGTH) {
            folded = folded.substring(0, MAX_LENGTH).replaceAll("-+$", "");
        }
        return folded.isEmpty() ? "organizer" : folded;
    }

    public String uniqueSlug(String rawName) {
        String base = slugify(rawName);
        if (!organizerRepository.existsBySlug(base)) {
            return base;
        }
        for (int i = 2; i < 10_000; i++) {
            String candidate = base + "-" + i;
            if (candidate.length() > 180) {
                candidate = base.substring(0, Math.min(base.length(), 160)) + "-" + i;
            }
            if (!organizerRepository.existsBySlug(candidate)) {
                return candidate;
            }
        }
        return base + "-" + System.currentTimeMillis();
    }
}
