package com.haloticket.event_service.transfer.dto;

import com.haloticket.event_service.transfer.entity.PlatformTransferPolicy;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Set;

public record PlatformTransferPolicyResponse(
        long version, boolean resaleEnabled, BigDecimal minResalePercent, BigDecimal maxResalePercent,
        BigDecimal maxServiceFeePercent, boolean giftEnabled, boolean requireGiftEkyc,
        int maxGiftCount, Instant updatedAt, String updatedBy) {

    public static PlatformTransferPolicyResponse from(PlatformTransferPolicy policy, boolean includeActor) {
        return new PlatformTransferPolicyResponse(
                policy.getVersion() == null ? 0 : policy.getVersion(), policy.isResaleEnabled(),
                policy.getMinResalePercent(), policy.getMaxResalePercent(), policy.getMaxServiceFeePercent(),
                policy.isGiftEnabled(), policy.isRequireGiftEkyc(), policy.getMaxGiftCount(), policy.getUpdatedAt(),
                includeActor ? policy.getUpdatedBy() : null);
    }

    public record Update(
            Long expectedVersion, Boolean resaleEnabled, BigDecimal minResalePercent, BigDecimal maxResalePercent,
            BigDecimal maxServiceFeePercent, Boolean giftEnabled, Boolean requireGiftEkyc, Integer maxGiftCount) {}

    public record Impact(int affectedEvents, Set<String> affectedResaleEventIds, Set<String> affectedGiftEventIds) {}
}
