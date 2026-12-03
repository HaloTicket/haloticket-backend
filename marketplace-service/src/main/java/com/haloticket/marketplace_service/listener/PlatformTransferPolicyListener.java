package com.haloticket.marketplace_service.listener;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.marketplace_service.dto.AdminTransferDtos.PolicyDraft;
import com.haloticket.marketplace_service.entity.OutboxEvent;
import com.haloticket.marketplace_service.entity.ProcessedEvent;
import com.haloticket.marketplace_service.enums.ListingStatus;
import com.haloticket.marketplace_service.enums.OutboxStatus;
import com.haloticket.marketplace_service.repository.OutboxEventRepository;
import com.haloticket.marketplace_service.repository.ProcessedEventRepository;
import com.haloticket.marketplace_service.repository.TicketListingRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static com.haloticket.marketplace_service.service.AdminTransferImpactService.affected;
import static com.haloticket.marketplace_service.service.AdminTransferImpactService.priceOrFeeOutside;

@Component
@RequiredArgsConstructor
public class PlatformTransferPolicyListener {
    private static final String CONSUMER = "marketplace-platform-transfer-policy";
    private static final String NOTICE_TYPE = "RESALE_PLATFORM_POLICY_CHANGED";

    private final ObjectMapper json;
    private final TicketListingRepository listings;
    private final ProcessedEventRepository processed;
    private final OutboxEventRepository outbox;

    @KafkaListener(topics = "haloticket.event.platform-transfer-policy.changed.v1", groupId = CONSUMER)
    @Transactional
    public void onPolicyChanged(String message) throws com.fasterxml.jackson.core.JsonProcessingException {
        var root = json.readTree(message);
        String messageId = root.path("messageId").asText();
        if (messageId.isBlank() || processed.existsByConsumerNameAndMessageId(CONSUMER, messageId)) return;
        var previous = resaleDraft(root.path("previous"));
        var current = resaleDraft(root);
        Set<String> oldEvents = eventIds(root.path("previousAffectedResaleEventIds"));
        Set<String> newEvents = eventIds(root.path("affectedResaleEventIds"));
        Instant now = Instant.now();
        String version = root.path("version").asText();
        processed.save(ProcessedEvent.builder().consumerName(CONSUMER).messageId(messageId).processedAt(now).build());

        var recipients = new HashSet<String>();
        for (var listing : listings.findAll((entity, query, cb) -> cb.and(
                cb.equal(entity.get("status"), ListingStatus.ACTIVE),
                cb.or(cb.isNull(entity.get("expiresAt")), cb.greaterThan(entity.get("expiresAt"), now))))) {
            boolean alreadyBlocked = !previous.resaleEnabled() || affected(oldEvents, listing.getEventId())
                    || priceOrFeeOutside(previous, listing);
            boolean blocked = !current.resaleEnabled() || affected(newEvents, listing.getEventId())
                    || priceOrFeeOutside(current, listing);
            if (!alreadyBlocked && blocked) recipients.add(listing.getSellerId());
        }
        for (String seller : recipients) {
            String variables = json.writeValueAsString(Map.of("link", "/profile?tab=tickets", "policyVersion", version));
            String payload = json.writeValueAsString(Map.of(
                    "recipientUserId", seller, "type", NOTICE_TYPE, "timestamp", now.toString(), "variables", variables,
                    "title", "Tin bán lại cần kiểm tra chính sách",
                    "message", "Một hoặc nhiều tin bán lại của bạn không còn phù hợp với chính sách chuyển nhượng mới. "
                            + "Người mua mới chưa thể giữ chỗ cho các tin này."));
            outbox.save(OutboxEvent.builder().aggregateType("PLATFORM_TRANSFER_POLICY").aggregateId(seller)
                    .eventType(NOTICE_TYPE).topic("haloticket.direct.notification.v1").payload(payload)
                    .status(OutboxStatus.PENDING).retryCount(0).build());
        }
    }

    private static PolicyDraft resaleDraft(com.fasterxml.jackson.databind.JsonNode node) {
        if (!node.path("resaleEnabled").isBoolean() || !node.path("minResalePercent").isNumber()
                || !node.path("maxResalePercent").isNumber() || !node.path("maxServiceFeePercent").isNumber()) {
            throw new IllegalArgumentException("Invalid resale policy event");
        }
        return new PolicyDraft(null, node.path("resaleEnabled").booleanValue(), node.path("minResalePercent").decimalValue(),
                node.path("maxResalePercent").decimalValue(), node.path("maxServiceFeePercent").decimalValue(),
                null, null, null);
    }

    private static Set<String> eventIds(com.fasterxml.jackson.databind.JsonNode node) {
        Set<String> ids = new HashSet<>();
        node.forEach(value -> ids.add(value.asText()));
        return ids;
    }
}
