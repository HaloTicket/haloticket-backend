package com.haloticket.event_service.interaction.document;

import lombok.*;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/** Theo dõi ảnh đánh giá gắn với chủ sở hữu và trạng thái gắn review (collection {@code interaction_media}). */
@Document("interaction_media")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class InteractionMediaDocument {

    @Id
    private String id;

    private String ownerUserId;
    private String objectKey;
    private String publicUrl;
    private String mimeType;
    private Integer width;
    private Integer height;
    private Long sizeBytes;

    /** PRESIGNED | UPLOADED | ATTACHED | DELETED */
    private String status;
    private String attachedReviewId;

    private Instant createdAt;
    private Instant updatedAt;
}
