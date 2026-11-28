package com.haloticket.event_service.blog.service;

import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.model.EventStatus;
import com.haloticket.event_service.event.repository.EventRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Xác định sự kiện liên kết nào được phép hiển thị công khai: đã duyệt, đang mở bán hoặc đã kết thúc và không phải sự kiện nội bộ.
 * Sự kiện đã hủy, nháp, chờ duyệt, bị từ chối hoặc riêng tư sẽ bị loại khỏi phản hồi Blog công khai.
 */
@Component
@RequiredArgsConstructor
public class BlogEventVisibility {
    private static final Set<EventStatus> PUBLIC = Set.of(EventStatus.APPROVED, EventStatus.LIVE, EventStatus.COMPLETED);

    private final EventRepository events;

    public Set<String> publicIds(Collection<String> ids) {
        if (ids.isEmpty()) return Set.of();
        return events.findAllById(ids).stream()
                .filter(e -> PUBLIC.contains(e.getEventStatus()) && !Boolean.TRUE.equals(e.getIsPrivate()))
                .map(Event::getId).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    public Set<String> existingIds(Collection<String> ids) {
        if (ids.isEmpty()) return Set.of();
        return events.findAllById(ids).stream().map(Event::getId).collect(Collectors.toCollection(LinkedHashSet::new));
    }
}
