package com.haloticket.event_service.interaction.service;

import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.entity.EventOrganizer;
import com.haloticket.event_service.event.repository.EventOrganizerRepository;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.interaction.document.ReviewDocument;
import com.haloticket.event_service.interaction.document.ReviewReplyDocument;
import com.haloticket.event_service.interaction.dto.InteractionDtos.*;
import com.haloticket.event_service.interaction.exception.InteractionException;
import com.haloticket.event_service.organizer.model.OrganizerVerificationStatus;
import com.haloticket.event_service.shared.client.InternalUserResponse;
import com.haloticket.event_service.shared.client.UserInternalServiceClient;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;

/** Tiện ích dùng chung cho Interaction Module: tra cứu Event/Organizer/User, phân trang, kiểm tra media và dựng DTO. */
@Component
@RequiredArgsConstructor
public class InteractionHelper {

    public static final int MAX_PAGE_SIZE = 50;
    public static final int MAX_CONTENT_LENGTH = 2000;
    public static final int MAX_REVIEW_MEDIA = 5;

    private final EventRepository eventRepository;
    private final EventOrganizerRepository organizerRepository;
    private final UserInternalServiceClient userInternalClient;

    @Value("${blog.media.public-base-url:}")
    private String mediaPublicBaseUrl;

    public static int clampPage(int page) {
        return Math.max(0, page);
    }

    public static int clampPageSize(int pageSize) {
        return Math.min(MAX_PAGE_SIZE, Math.max(1, pageSize));
    }

    public static <T> PageResult<T> pageResult(List<T> items, int page, int pageSize, long totalItems) {
        int totalPages = totalItems == 0 ? 0 : (int) Math.ceil((double) totalItems / pageSize);
        return new PageResult<>(items, page, pageSize, totalItems, totalPages);
    }

    public static Instant toInstant(LocalDateTime value) {
        return value == null ? null : value.atZone(ZoneId.systemDefault()).toInstant();
    }

    static void appendDateRange(List<Criteria> criteria, LocalDate dateFrom, LocalDate dateTo) {
        if (dateFrom == null && dateTo == null) return;
        Criteria date = Criteria.where("createdAt");
        if (dateFrom != null) date.gte(toInstant(dateFrom.atStartOfDay()));
        if (dateTo != null) date.lt(toInstant(dateTo.plusDays(1).atStartOfDay()));
        criteria.add(date);
    }

    record SortOrderValue(String field, Sort.Direction direction, Object value) {}

    static boolean existsWithId(MongoTemplate mongoTemplate, List<Criteria> baseCriteria, String id, Class<?> entityClass) {
        List<Criteria> check = new ArrayList<>(baseCriteria);
        check.add(Criteria.where("_id").is(id));
        return mongoTemplate.exists(new Query(new Criteria().andOperator(check.toArray(new Criteria[0]))), entityClass);
    }

    static long countBefore(
            MongoTemplate mongoTemplate,
            List<Criteria> baseCriteria,
            List<SortOrderValue> orders,
            String id,
            Class<?> entityClass) {
        List<Criteria> branches = new ArrayList<>();
        List<Criteria> equalPrefix = new ArrayList<>();
        for (SortOrderValue order : orders) {
            if (order.value() == null) {
                continue;
            }
            Criteria strictlyBetter = order.direction() == Sort.Direction.ASC
                    ? Criteria.where(order.field()).lt(order.value())
                    : Criteria.where(order.field()).gt(order.value());
            List<Criteria> branch = new ArrayList<>(equalPrefix);
            branch.add(strictlyBetter);
            branches.add(branch.size() == 1 ? branch.get(0) : new Criteria().andOperator(branch.toArray(new Criteria[0])));
            equalPrefix.add(Criteria.where(order.field()).is(order.value()));
        }
        List<Criteria> idBranch = new ArrayList<>(equalPrefix);
        idBranch.add(Criteria.where("_id").lt(id));
        branches.add(idBranch.size() == 1 ? idBranch.get(0) : new Criteria().andOperator(idBranch.toArray(new Criteria[0])));

        Criteria before = branches.size() == 1 ? branches.get(0) : new Criteria().orOperator(branches.toArray(new Criteria[0]));
        List<Criteria> rankCriteria = new ArrayList<>(baseCriteria);
        rankCriteria.add(before);
        return mongoTemplate.count(new Query(new Criteria().andOperator(rankCriteria.toArray(new Criteria[0]))), entityClass);
    }

    public static String normalizeOptionalContent(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return null;
        if (trimmed.length() > MAX_CONTENT_LENGTH) {
            throw new InteractionException(HttpStatus.BAD_REQUEST, "CONTENT_TOO_LONG",
                    "Nội dung tối đa " + MAX_CONTENT_LENGTH + " ký tự");
        }
        return trimmed;
    }

    public static String requireContent(String raw) {
        String normalized = normalizeOptionalContent(raw);
        if (normalized == null) {
            throw new InteractionException(HttpStatus.BAD_REQUEST, "CONTENT_REQUIRED", "Nội dung không được để trống");
        }
        return normalized;
    }

    public static List<ReviewDocument.MediaItem> validateReviewMedia(List<MediaInputDto> inputs) {
        if (inputs == null || inputs.isEmpty()) {
            return List.of();
        }
        if (inputs.size() > MAX_REVIEW_MEDIA) {
            throw new InteractionException(HttpStatus.BAD_REQUEST, "INVALID_REVIEW_MEDIA",
                    "Tối đa " + MAX_REVIEW_MEDIA + " ảnh đính kèm");
        }
        List<ReviewDocument.MediaItem> items = new ArrayList<>(inputs.size());
        for (MediaInputDto input : inputs) {
            if (input == null || input.objectKey() == null || input.objectKey().isBlank()) {
                throw new InteractionException(HttpStatus.BAD_REQUEST, "INVALID_REVIEW_MEDIA", "Thiếu objectKey ảnh");
            }
            String key = input.objectKey().trim();
            if (key.contains("..") || key.length() > 500) {
                throw new InteractionException(HttpStatus.BAD_REQUEST, "INVALID_REVIEW_MEDIA", "Đường dẫn ảnh không hợp lệ");
            }
            String type = (input.type() == null || input.type().isBlank()) ? "IMAGE" : input.type().trim().toUpperCase(Locale.ROOT);
            if (!"IMAGE".equals(type)) {
                throw new InteractionException(HttpStatus.BAD_REQUEST, "INVALID_REVIEW_MEDIA", "Chỉ hỗ trợ đính kèm hình ảnh");
            }
            items.add(ReviewDocument.MediaItem.builder().objectKey(key).type(type).build());
        }
        return items;
    }

    public List<MediaItemDto> toMediaDtos(List<ReviewDocument.MediaItem> media) {
        if (media == null || media.isEmpty()) return List.of();
        return media.stream()
                .map(m -> new MediaItemDto(
                        m.getObjectKey(),
                        m.getType(),
                        m.getUrl() != null && !m.getUrl().isBlank() ? m.getUrl() : resolveMediaUrl(m.getObjectKey())))
                .toList();
    }

    public String resolveMediaUrl(String objectKey) {
        if (objectKey == null || objectKey.isBlank()) return null;
        if (objectKey.startsWith("http://") || objectKey.startsWith("https://")) {
            return objectKey;
        }
        if (mediaPublicBaseUrl != null && !mediaPublicBaseUrl.isBlank()) {
            String cleanBase = mediaPublicBaseUrl.endsWith("/")
                    ? mediaPublicBaseUrl.substring(0, mediaPublicBaseUrl.length() - 1)
                    : mediaPublicBaseUrl;
            String cleanKey = objectKey.startsWith("/") ? objectKey.substring(1) : objectKey;
            return cleanBase + "/" + cleanKey;
        }
        return objectKey;
    }

    public Map<String, Event> eventsById(Collection<String> eventIds) {
        if (eventIds == null || eventIds.isEmpty()) return Map.of();
        Map<String, Event> map = new HashMap<>();
        eventRepository.findByIdInWithOrganizers(eventIds).forEach(e -> map.put(e.getId(), e));
        return map;
    }

    public Map<String, EventOrganizer> organizersById(Collection<String> organizerIds) {
        if (organizerIds == null || organizerIds.isEmpty()) return Map.of();
        Map<String, EventOrganizer> map = new HashMap<>();
        organizerRepository.findByIdIn(organizerIds).forEach(o -> map.put(o.getId(), o));
        return map;
    }

    public Map<String, InternalUserResponse> usersById(Collection<String> userIds) {
        if (userIds == null || userIds.isEmpty()) return Map.of();
        Map<String, InternalUserResponse> map = new HashMap<>();
        for (String uid : new LinkedHashSet<>(userIds)) {
            if (uid == null || uid.isBlank()) continue;
            try {
                InternalUserResponse user = userInternalClient.getUserById(uid);
                if (user != null) {
                    map.put(uid, user);
                }
            } catch (Exception ignored) {
                // Giữ null để fallback tên mặc định khi user-service tạm không phản hồi
            }
        }
        return map;
    }

    public static String displayUserName(InternalUserResponse user, String fallback) {
        if (user != null && user.getFullName() != null && !user.getFullName().isBlank()) {
            return user.getFullName();
        }
        return fallback;
    }

    public static String displayOrganizerName(EventOrganizer org) {
        return org != null && org.getName() != null && !org.getName().isBlank()
                ? org.getName()
                : "Ban tổ chức";
    }

    public static boolean isVerified(EventOrganizer org) {
        return org != null && org.getVerificationStatus() == OrganizerVerificationStatus.VERIFIED;
    }

    public ReviewReplyDto toReplyDto(ReviewReplyDocument reply, EventOrganizer org) {
        if (reply == null) return null;
        return new ReviewReplyDto(
                reply.getId(),
                reply.getReviewId(),
                reply.getOrganizerId(),
                displayOrganizerName(org),
                org != null ? org.getAvatarUrl() : null,
                isVerified(org),
                reply.getContent(),
                reply.getStatus() != null ? reply.getStatus().name() : null,
                reply.getCreatedAt(),
                reply.getUpdatedAt()
        );
    }
}
