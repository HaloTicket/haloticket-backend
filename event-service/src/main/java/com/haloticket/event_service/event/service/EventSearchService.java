package com.haloticket.event_service.event.service;

import com.haloticket.event_service.catalogconfig.dto.EventCategoryResponse;
import com.haloticket.event_service.catalogconfig.repository.EventCategoryRepository;
import com.haloticket.event_service.event.dto.EventResponse;
import com.haloticket.event_service.event.dto.EventSearchItem;
import com.haloticket.event_service.event.dto.EventSearchPage;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.SearchLog;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.event.repository.SearchLogRepository;
import com.haloticket.event_service.event.search.EventSearchCriteria;
import com.haloticket.event_service.event.search.EventSpecifications;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.Collectors;

/** Xử lý truy vấn công khai, tìm kiếm phân trang, danh mục và nhật ký từ khóa tìm kiếm của sự kiện. */
@Component
@RequiredArgsConstructor
class EventSearchService {

    private final EventRepository eventRepository;
    private final EventCategoryRepository eventCategoryRepository;
    private final SearchLogRepository searchLogRepository;
    private final EventResponseMapper responseMapper;

    /**
     * Lấy danh sách sự kiện công khai (đã duyệt và không riêng tư), mỗi sự kiện được ghép thêm vé từ ticket-service.
     * Bản nháp, chờ duyệt, bị từ chối và sự kiện riêng tư không có trong danh sách này.
     */
    List<EventResponse> getAllEvents() {
        return eventRepository.findPublicEvents().stream()
                .map(responseMapper::toEventResponse)
                .collect(Collectors.toList());
    }

    /**
     * Tìm kiếm sự kiện công khai ở phía máy chủ: chỉ sự kiện đã duyệt và không riêng tư, lọc theo từ khóa không dấu, thành phố, danh mục,
     * khoảng ngày và miễn phí, sắp xếp rồi phân trang. Kết quả gọn (không gọi ticket-service cho từng sự kiện).
     *
     * @param criteria tiêu chí tìm kiếm (số trang và kích thước được giới hạn trong khoảng hợp lệ)
     * @return một trang kết quả
     */
    @Transactional(readOnly = true)
    EventSearchPage searchEvents(EventSearchCriteria criteria) {
        EventSearchCriteria safe = criteria.normalized();
        Page<Event> page = eventRepository.findAll(EventSpecifications.forSearch(safe, LocalDateTime.now()), PageRequest.of(safe.page(), safe.size()));
        List<EventSearchItem> items = page.getContent().stream().map(event -> new EventSearchItem(
                event.getId(), event.getTitle(), event.getBannerUrl(), event.getThumbnailUrl(), event.getLocationName(),
                event.getAddress(), event.getCity(),
                event.getCategory() != null ? event.getCategory().getId() : null,
                event.getCategory() != null ? event.getCategory().getName() : null,
                event.getStartTime(), event.getEndTime(), event.getSaleStartTime(), event.getSaleEndTime(), event.getMinPrice())).toList();
        return new EventSearchPage(items, page.getNumber(), page.getSize(), page.getTotalElements(), page.getTotalPages());
    }

    /** Lấy các danh mục theo thứ tự hiển thị (vị trí rồi tên). */
    List<EventCategoryResponse> getAllCategories() {
        return eventCategoryRepository.findAllByOrderBySortOrderAscNameAsc().stream()
                .map(responseMapper::toCategoryResponse)
                .collect(Collectors.toList());
    }

    /**
     * Lấy các từ khóa được tìm nhiều nhất. Khi chưa có dữ liệu thì trả một danh sách từ khóa gợi ý cố định.
     * @param limit số từ khóa tối đa
     */
    List<String> getTopSearchedKeywords(int limit) {
        Pageable pageable = PageRequest.of(0, limit);
        List<String> topKeywords = searchLogRepository.findTopSearchedKeywords(pageable);
        if (topKeywords == null || topKeywords.isEmpty()) {
            return List.of("idecaf", "xoay tròn", "Pickleball World Cup");
        }
        return topKeywords;
    }

    /** Ghi nhận lượt tìm kiếm: chuẩn hóa từ khóa về chữ thường, tạo dòng mới nếu chưa có và tăng bộ đếm. Từ khóa rỗng bị bỏ qua. */
    void logSearchQuery(String query) {
        if (query == null || query.trim().isEmpty())
            return;
        String cleanQuery = query.trim().toLowerCase();
        SearchLog searchLog = searchLogRepository.findByQueryTermIgnoreCase(cleanQuery)
                .orElseGet(() -> SearchLog.builder()
                        .queryTerm(cleanQuery)
                        .searchCount(0L)
                        .build());
        searchLog.setSearchCount(searchLog.getSearchCount() + 1);
        searchLogRepository.save(searchLog);
    }
}

