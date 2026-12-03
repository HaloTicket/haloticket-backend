package com.haloticket.marketplace_service.service;

import com.haloticket.marketplace_service.client.EventServiceClient;
import com.haloticket.marketplace_service.client.EventServiceClient.PlatformTransferPolicy;
import com.haloticket.marketplace_service.client.EventServiceClient.ResalePolicyResponse;
import com.haloticket.marketplace_service.entity.EventTransferPolicyState;
import com.haloticket.marketplace_service.entity.TicketListing;
import com.haloticket.marketplace_service.entity.TicketMemberSnapshot;
import com.haloticket.marketplace_service.entity.TicketTransfer;
import com.haloticket.marketplace_service.repository.EventTransferPolicyStateRepository;
import feign.FeignException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Kiểm tra cổng chính sách chuyển nhượng của sự kiện (bán lại, tặng vé) dựa trên bản sao chính sách trong cơ sở dữ liệu.
 * Sự kiện chưa có chính sách được coi là cho phép (tương thích sự kiện cũ).
 */
@Service @RequiredArgsConstructor
public class EventTransferPolicyService {
    private static final BigDecimal DEFAULT_RESALE_FEE = new BigDecimal("5");
    private final EventTransferPolicyStateRepository repo;
    private final EventServiceClient events;

    public String resalePlatformViolation(ResalePolicyResponse eventPolicy) {
        return resalePlatformViolation(currentPlatformPolicy(), eventPolicy);
    }

    public void requireNewGiftAllowed(boolean requireEkyc, int maxGiftCount) {
        PlatformTransferPolicy policy = currentPlatformPolicy();
        if (!policy.giftEnabled()) blocked("GIFT_DISABLED_BY_PLATFORM");
        if ((policy.requireGiftEkyc() && !requireEkyc)
                || (policy.maxGiftCount() > 0 && (maxGiftCount == 0 || maxGiftCount > policy.maxGiftCount()))) {
            blocked("PLATFORM_GIFT_POLICY_UPDATE_REQUIRED");
        }
    }

    public void applyCurrentGiftLimits(TicketTransfer transfer) {
        PlatformTransferPolicy policy = currentPlatformPolicy();
        if (!policy.giftEnabled()) blocked("GIFT_DISABLED_BY_PLATFORM");
        transfer.setRequireEkyc(transfer.isRequireEkyc() || policy.requireGiftEkyc());
        int eventLimit = transfer.getMaxGiftCount();
        if (policy.maxGiftCount() > 0 && (eventLimit == 0 || eventLimit > policy.maxGiftCount())) {
            transfer.setMaxGiftCount(policy.maxGiftCount());
        }
    }

    public void requireNewResalePurchaseAllowed(TicketListing listing, List<TicketMemberSnapshot> tickets) {
        PlatformTransferPolicy policy = currentPlatformPolicy();
        if (!policy.resaleEnabled()) blocked("RESALE_DISABLED_BY_PLATFORM");
        ResalePolicyResponse eventPolicy = currentEventResalePolicy(listing.getEventId());
        BigDecimal feeLimit = policy.maxServiceFeePercent();
        BigDecimal min = policy.minResalePercent();
        BigDecimal max = policy.maxResalePercent();
        if (eventPolicy != null) {
            String violation = resalePlatformViolation(policy, eventPolicy);
            if (violation != null) blocked(violation);
            Instant now = Instant.now();
            if (!eventPolicy.enabled()) blocked("RESALE_DISABLED_BY_EVENT");
            if (eventPolicy.opensAt() != null && now.isBefore(eventPolicy.opensAt())) blocked("RESALE_NOT_STARTED");
            if (eventPolicy.closesAt() != null && !now.isBefore(eventPolicy.closesAt())) blocked("RESALE_CLOSED");
            if ("SELECTED".equals(eventPolicy.ticketTypeScope()) && tickets.stream().anyMatch(ticket ->
                    eventPolicy.allowedTicketTypeIds() == null || !eventPolicy.allowedTicketTypeIds().contains(ticket.getTicketTypeId()))) {
                blocked("LISTING_POLICY_CHANGED");
            }
            min = eventPolicy.minPricePercent();
            max = eventPolicy.maxPricePercent();
            feeLimit = fee(eventPolicy.serviceFeePercent());
        }
        if (fee(listing.getServiceFeePercent()).compareTo(feeLimit) > 0) blocked("LISTING_POLICY_CHANGED");
        BigDecimal priceTimes100 = listing.getPrice().movePointRight(2);
        for (TicketMemberSnapshot ticket : tickets) {
            BigDecimal original = ticket.getOriginalPrice();
            if (original == null || priceTimes100.compareTo(original.multiply(min)) < 0
                    || priceTimes100.compareTo(original.multiply(max)) > 0) {
                blocked("LISTING_POLICY_CHANGED");
            }
        }
    }

    private static String resalePlatformViolation(PlatformTransferPolicy policy, ResalePolicyResponse eventPolicy) {
        if (!policy.resaleEnabled()) return "RESALE_DISABLED_BY_PLATFORM";
        return eventPolicy.minPricePercent() == null || eventPolicy.maxPricePercent() == null
                || eventPolicy.minPricePercent().compareTo(policy.minResalePercent()) < 0
                || eventPolicy.maxPricePercent().compareTo(policy.maxResalePercent()) > 0
                || fee(eventPolicy.serviceFeePercent()).compareTo(policy.maxServiceFeePercent()) > 0
                ? "PLATFORM_RESALE_POLICY_UPDATE_REQUIRED" : null;
    }

    private PlatformTransferPolicy currentPlatformPolicy() {
        try {
            PlatformTransferPolicy policy = events.getPlatformTransferPolicy();
            if (policy == null || policy.minResalePercent() == null || policy.maxResalePercent() == null
                    || policy.maxServiceFeePercent() == null) throw new IllegalStateException("Missing transfer policy");
            return policy;
        } catch (Exception cause) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "POLICY_SERVICE_UNAVAILABLE", cause);
        }
    }

    private ResalePolicyResponse currentEventResalePolicy(String eventId) {
        if (eventId == null) return null;
        try {
            return events.getPublicResalePolicy(eventId);
        } catch (FeignException.NotFound ignored) {
            return null;
        } catch (Exception cause) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "POLICY_SERVICE_UNAVAILABLE", cause);
        }
    }

    private static BigDecimal fee(BigDecimal configured) {
        return configured == null ? DEFAULT_RESALE_FEE : configured;
    }

    private static void blocked(String reason) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }

    /**
     * Bảo đảm sự kiện đang cho phép bán lại vé.
     *
     * @param eventId mã sự kiện
     * @throws ResponseStatusException HTTP 403 với mã {@code RESALE_DISABLED_BY_EVENT}, {@code RESALE_NOT_STARTED}
     *         hoặc {@code RESALE_CLOSED} khi bán lại bị tắt, chưa mở hoặc đã đóng
     */
    public void requireResaleEnabled(String eventId) {
        Optional<EventTransferPolicyState> opt = repo.findById(eventId);
        if (opt.isEmpty()) return; // chưa có cổng chính sách thì mặc định cho phép (sự kiện cũ trước khi cấu hình chính sách)
        EventTransferPolicyState s = opt.get();
        if (!s.isResaleEnabled()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "RESALE_DISABLED_BY_EVENT");
        Instant now = Instant.now();
        if (s.getResaleOpensAt() != null && now.isBefore(s.getResaleOpensAt()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "RESALE_NOT_STARTED");
        if (s.getResaleClosesAt() != null && now.isAfter(s.getResaleClosesAt()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "RESALE_CLOSED");
    }

    /**
     * Bảo đảm sự kiện đang cho phép tặng vé.
     *
     * @param eventId mã sự kiện
     * @throws ResponseStatusException HTTP 403 với mã {@code GIFT_DISABLED_BY_EVENT}, {@code GIFT_NOT_STARTED}
     *         hoặc {@code GIFT_CLOSED} khi tặng vé bị tắt, chưa mở hoặc đã đóng
     */
    public void requireGiftEnabled(String eventId) {
        Optional<EventTransferPolicyState> opt = repo.findById(eventId);
        if (opt.isEmpty()) return; // sự kiện cũ: mặc định cho phép
        EventTransferPolicyState s = opt.get();
        if (!s.isGiftEnabled()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "GIFT_DISABLED_BY_EVENT");
        Instant now = Instant.now();
        if (s.getGiftOpensAt() != null && now.isBefore(s.getGiftOpensAt()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "GIFT_NOT_STARTED");
        if (s.getGiftClosesAt() != null && now.isAfter(s.getGiftClosesAt()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "GIFT_CLOSED");
    }

    /**
     * Lấy bản sao chính sách chuyển nhượng của sự kiện.
     *
     * @param eventId mã sự kiện
     * @return chính sách nếu đã được cấu hình
     */
    public Optional<EventTransferPolicyState> getState(String eventId) {
        return repo.findById(eventId);
    }
}
