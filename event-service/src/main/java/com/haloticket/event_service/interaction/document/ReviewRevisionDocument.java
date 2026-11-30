package com.haloticket.event_service.interaction.document;

import lombok.*;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;
import java.util.List;

/** Lịch sử chỉnh sửa đánh giá phục vụ đối soát và giải quyết tranh chấp (collection {@code review_revisions}). */
@Document("review_revisions")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ReviewRevisionDocument {

    @Id
    private String id;

    private String reviewId;
    private long version;
    private Integer rating;
    private String content;
    private List<ReviewDocument.MediaItem> media;
    private String editedBy;
    private Instant createdAt;
}
