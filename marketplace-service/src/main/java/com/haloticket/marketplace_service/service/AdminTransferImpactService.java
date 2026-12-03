package com.haloticket.marketplace_service.service;

import com.haloticket.marketplace_service.client.AdminTransferDirectoryClient;
import com.haloticket.marketplace_service.dto.AdminTransferDtos.PolicyDraft;
import com.haloticket.marketplace_service.dto.AdminTransferDtos.PolicyImpact;
import com.haloticket.marketplace_service.entity.TicketListing;
import com.haloticket.marketplace_service.entity.TicketMemberSnapshot;
import com.haloticket.marketplace_service.enums.*;
import com.haloticket.marketplace_service.repository.TicketListingRepository;
import com.haloticket.marketplace_service.repository.TicketTransferRepository;
import feign.FeignException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class AdminTransferImpactService {
    private final AdminTransferDirectoryClient events;
    private final TicketListingRepository listings;
    private final TicketTransferRepository gifts;

    @Transactional(readOnly = true)
    public PolicyImpact estimate(String token, PolicyDraft draft) {
        AdminTransferDirectoryClient.EventImpact impact;
        try {
            impact = events.impact(token, draft);
        } catch (FeignException.Conflict ignored) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "POLICY_CHANGED");
        } catch (FeignException.UnprocessableEntity ignored) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_PLATFORM_POLICY");
        }
        Set<String> resaleEvents = impact.affectedResaleEventIds();
        Set<String> giftEvents = impact.affectedGiftEventIds();
        if (resaleEvents == null || giftEvents == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "POLICY_IMPACT_UNAVAILABLE");
        }
        long active = 0;
        long reserved = 0;
        long paying = 0;
        Instant now = Instant.now();
        for (TicketListing listing : listings.findAll((root, query, cb) -> cb.and(
                root.get("status").in(ListingStatus.ACTIVE, ListingStatus.RESERVED),
                cb.or(cb.isNull(root.get("expiresAt")), cb.greaterThan(root.get("expiresAt"), now),
                        cb.equal(root.get("status"), ListingStatus.RESERVED))))) {
            if (draft.resaleEnabled() && !affected(resaleEvents, listing.getEventId()) && !priceOrFeeOutside(draft, listing)) continue;
            if (listing.getStatus() == ListingStatus.ACTIVE) active++;
            else {
                reserved++;
                paying += listing.getTransactions().stream().filter(transaction ->
                        transaction.getStatus() == MarketplaceTransactionStatus.PAYMENT_PROCESSING
                                || transaction.getStatus() == MarketplaceTransactionStatus.TRANSFERRING).count();
            }
        }
        long pending = gifts.findAll((root, query, cb) -> cb.and(
                        cb.equal(root.get("type"), TransferType.GIFT), cb.equal(root.get("status"), TransferStatus.PENDING),
                        cb.greaterThan(root.get("invitationExpiresAt"), now)))
                .stream().filter(gift -> !draft.giftEnabled() || affected(giftEvents, gift.getEventId())
                        || draft.requireGiftEkyc() && !gift.isRequireEkyc()
                        || draft.maxGiftCount() > 0 && (gift.getMaxGiftCount() == 0 || gift.getMaxGiftCount() > draft.maxGiftCount()))
                .count();
        return new PolicyImpact(impact.affectedEvents(), active, reserved, pending, paying);
    }

    public static boolean affected(Set<String> events, String eventId) {
        return eventId != null && events.contains(eventId);
    }

    public static boolean priceOrFeeOutside(PolicyDraft draft, TicketListing listing) {
        if (listing.getServiceFeePercent() != null
                && listing.getServiceFeePercent().compareTo(draft.maxServiceFeePercent()) > 0) return true;
        List<TicketMemberSnapshot> remaining = listing.remainingMembers();
        return remaining.isEmpty()
                ? outside(draft, listing.getPrice(), listing.getOriginalPrice())
                : remaining.stream().anyMatch(ticket -> outside(draft, listing.getPrice(), ticket.getOriginalPrice()));
    }

    private static boolean outside(PolicyDraft draft, BigDecimal price, BigDecimal faceValue) {
        if (faceValue == null) return false;
        BigDecimal scaledPrice = price.movePointRight(2);
        return scaledPrice.compareTo(faceValue.multiply(draft.minResalePercent())) < 0
                || scaledPrice.compareTo(faceValue.multiply(draft.maxResalePercent())) > 0;
    }
}
