package com.haloticket.marketplace_service.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.marketplace_service.client.*;
import com.haloticket.marketplace_service.dto.AdminTransferDtos.Filter;
import com.haloticket.marketplace_service.dto.AdminTransferDtos.PolicyDraft;
import com.haloticket.marketplace_service.entity.*;
import com.haloticket.marketplace_service.enums.*;
import com.haloticket.marketplace_service.listener.PlatformTransferPolicyListener;
import com.haloticket.marketplace_service.repository.*;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AdminTransferServiceTest {
    private final TicketListingRepository listings = mock(TicketListingRepository.class);
    private final TicketTransferRepository gifts = mock(TicketTransferRepository.class);
    private final MarketplaceTransactionRepository transactions = mock(MarketplaceTransactionRepository.class);
    private final MarketplaceSagaRepository sagas = mock(MarketplaceSagaRepository.class);
    private final AdminTransferAuditRepository audit = mock(AdminTransferAuditRepository.class);
    private final TicketListingService workflow = mock(TicketListingService.class);
    private final AdminTransferDirectoryClient events = mock(AdminTransferDirectoryClient.class);
    private final AdminTransferPaymentClient payments = mock(AdminTransferPaymentClient.class);
    private final AdminTransferModerationService moderation = new AdminTransferModerationService(
            listings, gifts, transactions, sagas, audit, workflow);
    private final AdminTransferQueryService query = new AdminTransferQueryService(listings, gifts, transactions, sagas, audit,
            events, mock(AdminTransferUserClient.class), payments, mock(AdminTransferTicketClient.class),
            mock(SellerSettlementRepository.class), moderation);

    @Test
    void adminCannotRemoveOrPauseListingDuringPayment() {
        var row = listing(ListingStatus.ACTIVE);
        when(listings.findByIdForUpdate("listing")).thenReturn(Optional.of(row));
        when(transactions.existsByTicketListing_IdAndStatusIn(eq("listing"), argThat(statuses ->
                statuses.contains(MarketplaceTransactionStatus.TRANSFERRING)))).thenReturn(true);

        assertThatThrownBy(() -> moderation.moderateListing("admin", "listing", "dispute", false))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
        assertThatThrownBy(() -> moderation.moderateListing("admin", "listing", "dispute", true))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
        assertThat(row.getStatus()).isEqualTo(ListingStatus.ACTIVE);
        verifyNoInteractions(workflow, audit);
    }

    @Test
    void retryingPauseWritesOneAuditAndDoesNotReleaseTickets() {
        var row = listing(ListingStatus.ACTIVE);
        when(listings.findByIdForUpdate("listing")).thenReturn(Optional.of(row));

        moderation.moderateListing("admin", "listing", " review ", true);
        moderation.moderateListing("admin", "listing", "review", true);

        assertThat(row.getStatus()).isEqualTo(ListingStatus.PAUSED_BY_EVENT);
        assertThat(row.getPauseReason()).isEqualTo(AdminTransferModerationService.MANUAL_PAUSE);
        var record = ArgumentCaptor.forClass(AdminTransferAudit.class);
        verify(audit).save(record.capture());
        assertThat(record.getValue().getReason()).isEqualTo("review");
        assertThat(record.getValue().getActorId()).isEqualTo("admin");
        verifyNoInteractions(workflow);
    }

    @Test
    void giftCannotBeCancelledOnceRecipientStartedOwnershipTransfer() {
        when(sagas.findByIdForUpdate("gift-saga")).thenReturn(Optional.of(MarketplaceSaga.builder()
                .type("GIFT_TRANSFER").state(SagaState.WAITING_TRANSFER).build()));
        when(gifts.findBySagaIdForUpdate("gift-saga")).thenReturn(Optional.of(TicketTransfer.builder()
                .type(TransferType.GIFT).status(TransferStatus.PENDING)
                .invitationExpiresAt(Instant.now().plusSeconds(600)).build()));
        assertThatThrownBy(() -> moderation.cancelGift("admin", "gift-saga", "review"))
                .hasMessageContaining("GIFT_NOT_CANCELLABLE");
        verifyNoInteractions(workflow, audit);
    }

    @Test
    void giftFailureRequestsReleaseOnceAndKeepsOwnershipUntouched() {
        var saga = MarketplaceSaga.builder().type("GIFT_TRANSFER").state(SagaState.WAITING_TRANSFER).build();
        var gift = TicketTransfer.builder().type(TransferType.GIFT).status(TransferStatus.PENDING).build();
        when(sagas.findByIdForUpdate("gift")).thenReturn(Optional.of(saga));
        when(gifts.findBySagaIdForUpdate("gift")).thenReturn(Optional.of(gift));
        doAnswer(call -> { saga.setState(SagaState.COMPENSATING); return null; })
                .when(workflow).requestRelease("gift", GiftTransferFailureService.REJECTED);
        var service = new GiftTransferFailureService(sagas, gifts, workflow);
        service.handle("gift");
        service.handle("gift");
        assertThat(gift.getStatus()).isEqualTo(TransferStatus.PENDING);
        assertThat(gift.getCancellationReason()).isEqualTo(GiftTransferFailureService.REJECTED);
        verify(workflow).requestRelease("gift", GiftTransferFailureService.REJECTED);
    }

    @Test
    void onlyAnAuthoritativeMatchingRefundResolvesPaymentIssue() {
        var payment = MarketplaceTransaction.builder().id("txn").ticketListing(listing(ListingStatus.RESERVED))
                .status(MarketplaceTransactionStatus.REFUND_PENDING).paymentId("payment").updatedAt(Instant.now()).build();
        when(transactions.findById("txn")).thenReturn(Optional.of(payment));
        when(events.events("admin-token", "ALL")).thenReturn(List.of());
        when(payments.evidence("admin-token", "payment"))
                .thenReturn(new AdminTransferPaymentClient.Evidence("other-txn", "REFUNDED", "VNPAY"))
                .thenReturn(new AdminTransferPaymentClient.Evidence("txn", "REFUNDED", "VNPAY"));
        String id = "OWNERSHIP_TRANSFER_FAILED:txn";

        var unverified = query.issue(id, "admin-token");
        assertThat(unverified.status()).isEqualTo("OPEN");
        assertThat(unverified.actionUrl()).isNull();
        assertThat(unverified.canResolve()).isFalse();
        var refunded = query.issue(id, "admin-token");
        assertThat(refunded.status()).isEqualTo("RESOLVED");
        assertThat(refunded.actionUrl()).endsWith("transferIssue=OWNERSHIP_TRANSFER_FAILED%3Atxn");
        assertThat(refunded.canReview()).isFalse();
        assertThat(payment.getStatus()).isEqualTo(MarketplaceTransactionStatus.REFUND_PENDING);
    }

    @Test
    void reportCountsCompletedTicketsAcrossPartialResalesAndUsesHaNoiDates() {
        LocalDate from = LocalDate.of(2026, 12, 1);
        var row = listing(ListingStatus.ACTIVE);
        var current = MarketplaceTransaction.builder().ticketListing(row).ticketIds(Set.of("one", "two"))
                .completedAt(Instant.parse("2026-11-30T18:00:00Z")).build();
        var previous = MarketplaceTransaction.builder().ticketListing(row).ticketIds(Set.of("three"))
                .completedAt(Instant.parse("2026-11-30T15:00:00Z")).build();
        when(transactions.findAll(any(Specification.class))).thenReturn(List.of(current, previous));
        when(listings.findAll(any(Specification.class))).thenReturn(List.of(row), List.of());
        when(gifts.findAll(any(Specification.class))).thenReturn(List.of(TicketTransfer.builder().eventId("event")
                .transferredAt(Instant.parse("2026-12-01T16:00:00Z")).build()));
        when(events.events("admin-token", "ALL")).thenReturn(List.of(
                new AdminTransferDirectoryClient.Event("event", "Show", "org", "Organizer", List.of())));
        var filter = new Filter(null, null, null, null, null, null, null, null, null, from,
                from.plusDays(1), "total", "desc", null);

        var report = query.overview(filter, 0, 10, "admin-token");

        assertThat(report.current().listings()).isEqualTo(1);
        assertThat(report.current().resales()).isEqualTo(2);
        assertThat(report.current().gifts()).isEqualTo(1);
        assertThat(report.previous().resales()).isEqualTo(1);
        assertThat(report.timeline()).hasSize(2);
        assertThat(report.timeline().getFirst().date()).isEqualTo(from);
        assertThat(report.timeline().getFirst().resales()).isEqualTo(2);
        assertThat(report.timeline().getLast().resales()).isZero();
        assertThat(report.events().content()).singleElement().satisfies(result -> {
            assertThat(result.organizerName()).isEqualTo("Organizer");
            assertThat(result.resales()).isEqualTo(2);
        });
    }

    @Test
    void impactSeparatesActiveListingsFromAlreadyPayingReservations() {
        var draft = new PolicyDraft(1L, false, BigDecimal.valueOf(80), BigDecimal.valueOf(120), BigDecimal.valueOf(5),
                true, false, 3);
        var reserved = listing(ListingStatus.RESERVED);
        reserved.getTransactions().add(MarketplaceTransaction.builder().status(MarketplaceTransactionStatus.PAYMENT_PROCESSING).build());
        when(events.impact("admin-token", draft)).thenReturn(new AdminTransferDirectoryClient.EventImpact(1, Set.of("event"), Set.of()));
        when(listings.findAll(any(Specification.class))).thenReturn(List.of(listing(ListingStatus.ACTIVE), reserved));
        when(gifts.findAll(any(Specification.class))).thenReturn(List.of());

        var preview = new AdminTransferImpactService(events, listings, gifts).estimate("admin-token", draft);

        assertThat(preview.activeListings()).isEqualTo(1);
        assertThat(preview.reservedListings()).isEqualTo(1);
        assertThat(preview.paymentInProgress()).isEqualTo(1);
        assertThat(reserved.getStatus()).isEqualTo(ListingStatus.RESERVED);
        verify(listings, never()).save(any());
    }

    @Test
    void oneSellerNoticeForNewlyIneligibleListingsAndNoDuplicateOnReplay() throws Exception {
        var processed = mock(ProcessedEventRepository.class);
        var outbox = mock(OutboxEventRepository.class);
        var first = listing(ListingStatus.ACTIVE);
        var second = listing(ListingStatus.ACTIVE);
        second.setId("another-listing");
        when(listings.findAll(any(Specification.class))).thenReturn(List.of(first, second));
        when(processed.existsByConsumerNameAndMessageId(anyString(), eq("policy-change"))).thenReturn(false, true);
        var listener = new PlatformTransferPolicyListener(new ObjectMapper(), listings, processed, outbox);
        String event = """
                {"messageId":"policy-change","version":2,
                 "resaleEnabled":true,"minResalePercent":90,"maxResalePercent":110,"maxServiceFeePercent":5,
                 "affectedResaleEventIds":[],"previousAffectedResaleEventIds":[],
                 "previous":{"resaleEnabled":true,"minResalePercent":80,"maxResalePercent":120,"maxServiceFeePercent":5}}
                """;

        listener.onPolicyChanged(event);
        listener.onPolicyChanged(event);

        var capturedNotice = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outbox).save(capturedNotice.capture());
        assertThat(capturedNotice.getValue().getTopic()).isEqualTo("haloticket.direct.notification.v1");
        assertThat(capturedNotice.getValue().getAggregateId()).isEqualTo("seller");
        assertThat(first.getStatus()).isEqualTo(ListingStatus.ACTIVE);
        verify(listings, never()).save(any());
    }

    private static TicketListing listing(ListingStatus state) {
        return TicketListing.builder().id("listing").eventId("event").ticketId("ticket").sellerId("seller")
                .createdAt(Instant.parse("2026-11-30T18:00:00Z")).status(state)
                .price(BigDecimal.valueOf(350_000)).originalPrice(BigDecimal.valueOf(400_000)).build();
    }
}
