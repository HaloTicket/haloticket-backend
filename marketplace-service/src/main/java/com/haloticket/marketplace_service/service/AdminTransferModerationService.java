package com.haloticket.marketplace_service.service;

import com.haloticket.marketplace_service.entity.AdminTransferAudit;
import com.haloticket.marketplace_service.entity.MarketplaceTransaction;
import com.haloticket.marketplace_service.entity.MarketplaceSaga;
import com.haloticket.marketplace_service.entity.TicketListing;
import com.haloticket.marketplace_service.entity.TicketTransfer;
import com.haloticket.marketplace_service.enums.ListingStatus;
import com.haloticket.marketplace_service.enums.MarketplaceTransactionStatus;
import com.haloticket.marketplace_service.enums.SagaState;
import com.haloticket.marketplace_service.enums.TransferStatus;
import com.haloticket.marketplace_service.enums.TransferType;
import com.haloticket.marketplace_service.repository.*;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.EnumSet;

@Service
@RequiredArgsConstructor
public class AdminTransferModerationService {
    static final String LISTING = "LISTING";
    static final String GIFT = "GIFT";
    static final String ISSUE = "ISSUE";
    static final String PRICE_ISSUE = "PRICE_LIMIT";
    static final String PAYMENT_ISSUE = "OWNERSHIP_TRANSFER_FAILED";
    static final String GIFT_ISSUE = "GIFT_TRANSFER_FAILED";
    static final String IN_PROGRESS = "IN_PROGRESS";
    static final String RESOLVED = "RESOLVED";
    static final String MANUAL_PAUSE = "ADMIN_MANUAL_PAUSE";

    private static final EnumSet<ListingStatus> REMOVABLE = EnumSet.of(
            ListingStatus.ACTIVE, ListingStatus.PENDING_APPROVAL, ListingStatus.PAUSED_BY_EVENT);
    private static final EnumSet<MarketplaceTransactionStatus> PAYMENT_IN_FLIGHT = EnumSet.of(
            MarketplaceTransactionStatus.PENDING_PAYMENT, MarketplaceTransactionStatus.PAYMENT_PROCESSING,
            MarketplaceTransactionStatus.TRANSFERRING, MarketplaceTransactionStatus.REFUND_PENDING);

    private final TicketListingRepository listings;
    private final TicketTransferRepository transfers;
    private final MarketplaceTransactionRepository transactions;
    private final MarketplaceSagaRepository sagas;
    private final AdminTransferAuditRepository audit;
    private final TicketListingService workflow;

    @Transactional
    public void moderateListing(String actor, String id, String reason, boolean pause) {
        reason = validReason(reason);
        TicketListing listing = listings.findByIdForUpdate(id).orElseThrow(AdminTransferModerationService::notFound);
        if (pause && listing.getStatus() == ListingStatus.PAUSED_BY_EVENT && MANUAL_PAUSE.equals(listing.getPauseReason())
                || !pause && listing.getStatus() == ListingStatus.CANCELLED) return;
        if (pause ? !canPause(listing) : !canRemove(listing)) {
            throw conflict("LISTING_NOT_MODERATABLE");
        }
        if (pause) {
            listing.setStatus(ListingStatus.PAUSED_BY_EVENT);
            listing.setPauseReason(MANUAL_PAUSE);
            listings.save(listing);
        } else {
            workflow.cancelListingAsOrganizer(actor, listing.getEventId(), id, reason);
        }
        record(LISTING, id, pause ? "PAUSED_BY_ADMIN" : "REMOVED_BY_ADMIN", reason, actor);
    }

    @Transactional
    public void cancelGift(String actor, String id, String reason) {
        reason = validReason(reason);
        var saga = sagas.findByIdForUpdate(id).orElseThrow(AdminTransferModerationService::notFound);
        var transfer = transfers.findBySagaIdForUpdate(id)
                .filter(value -> value.getType() == TransferType.GIFT).orElseThrow(AdminTransferModerationService::notFound);
        if (transfer.getStatus() == TransferStatus.CANCELLED) return;
        if (saga.getState() != SagaState.WAITING_RECIPIENT || !isGiftAwaitingRecipient(transfer)) {
            throw conflict("GIFT_NOT_CANCELLABLE");
        }
        workflow.cancelGiftAsOrganizer(actor, transfer.getEventId(), id, reason);
        record(GIFT, id, "CANCELLED_BY_ADMIN", reason, actor);
    }

    @Transactional
    public void review(String actor, String id, String status, String reason) {
        reason = validReason(reason);
        if (!IN_PROGRESS.equals(status) && !RESOLVED.equals(status)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_REVIEW_STATUS");
        }
        String[] parts = id.split(":", 2);
        if (parts.length != 2 || parts[1].isBlank()) throw notFound();
        switch (parts[0]) {
            case PRICE_ISSUE -> {
                TicketListing listing = listings.findByIdForUpdate(parts[1])
                        .filter(AdminTransferModerationService::violatesPriceLimit).orElseThrow(AdminTransferModerationService::notFound);
                if (RESOLVED.equals(status) && listing.getStatus() == ListingStatus.ACTIVE) {
                    throw conflict("REMOVE_OR_PAUSE_LISTING_FIRST");
                }
            }
            case PAYMENT_ISSUE -> {
                MarketplaceTransaction transaction = transactions.findAdminIssueForUpdate(parts[1])
                        .filter(value -> hasPaymentIssue(value, paymentSaga(value)))
                        .orElseThrow(AdminTransferModerationService::notFound);
                if (RESOLVED.equals(status) || paymentCompleted(transaction)) {
                    throw conflict("PAYMENT_SOURCE_CONTROLS_RESOLUTION");
                }
            }
            case GIFT_ISSUE -> {
                var saga = sagas.findByIdForUpdate(parts[1])
                        .filter(value -> GiftTransferFailureService.REJECTED.equals(value.getLastError()))
                        .orElseThrow(AdminTransferModerationService::notFound);
                transfers.findBySagaIdForUpdate(parts[1]).filter(value -> value.getType() == TransferType.GIFT)
                        .orElseThrow(AdminTransferModerationService::notFound);
                if (RESOLVED.equals(status) && saga.getState() != SagaState.COMPENSATED) {
                    throw conflict("TICKET_RELEASE_PENDING");
                }
            }
            default -> throw notFound();
        }
        String previous = audit.findFirstByTargetTypeAndTargetIdOrderByRecordedAtDesc(ISSUE, id)
                .map(AdminTransferAudit::getAction).orElse("OPEN");
        if (previous.equals(status)) return;
        if (RESOLVED.equals(previous)) throw conflict("ISSUE_ALREADY_RESOLVED");
        record(ISSUE, id, status, reason, actor);
    }

    boolean canRemove(TicketListing listing) {
        return REMOVABLE.contains(listing.getStatus()) && !paymentInFlight(listing.getId());
    }

    boolean canPause(TicketListing listing) {
        return listing.getStatus() == ListingStatus.ACTIVE && !paymentInFlight(listing.getId());
    }

    private boolean paymentInFlight(String id) {
        return transactions.existsByTicketListing_IdAndStatusIn(id, PAYMENT_IN_FLIGHT);
    }

    static boolean isGiftAwaitingRecipient(TicketTransfer gift) {
        return gift.getStatus() == TransferStatus.PENDING
                && gift.getInvitationExpiresAt() != null && gift.getInvitationExpiresAt().isAfter(Instant.now());
    }

    static boolean violatesPriceLimit(TicketListing listing) {
        return listing.getMinPriceSnapshot() != null && listing.getPrice().compareTo(listing.getMinPriceSnapshot()) < 0
                || listing.getMaxPriceSnapshot() != null && listing.getPrice().compareTo(listing.getMaxPriceSnapshot()) > 0;
    }

    private MarketplaceSaga paymentSaga(MarketplaceTransaction transaction) {
        return transaction.getSagaId() == null ? null : sagas.findById(transaction.getSagaId()).orElse(null);
    }

    static boolean hasPaymentIssue(MarketplaceTransaction transaction, MarketplaceSaga saga) {
        if (transaction.getStatus() == MarketplaceTransactionStatus.REFUND_PENDING
                || transaction.getStatus() == MarketplaceTransactionStatus.REFUNDED) return true;
        if (saga == null || transaction.getPaymentId() == null || saga.getDeadlineAt() == null
                || saga.getRetryCount() == null || saga.getRetryCount() == 0) return false;
        return switch (transaction.getStatus()) {
            case TRANSFERRING -> saga.getState() == SagaState.WAITING_TRANSFER && saga.getDeadlineAt().isBefore(Instant.now());
            case COMPLETED -> transaction.getCompletedAt() != null && saga.getDeadlineAt().isBefore(transaction.getCompletedAt());
            default -> false;
        };
    }

    static boolean paymentCompleted(MarketplaceTransaction transaction) {
        return transaction.getStatus() == MarketplaceTransactionStatus.REFUNDED
                || transaction.getStatus() == MarketplaceTransactionStatus.COMPLETED;
    }

    private void record(String targetType, String targetId, String action, String reason, String actor) {
        audit.save(AdminTransferAudit.builder().targetType(targetType).targetId(targetId).action(action)
                .reason(reason).actorId(actor).recordedAt(Instant.now()).build());
    }

    private static String validReason(String reason) {
        if (reason == null || reason.isBlank() || reason.strip().length() > 1000) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "REASON_REQUIRED");
        }
        return reason.strip();
    }

    static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "TRANSFER_RECORD_NOT_FOUND");
    }

    private static ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }
}
