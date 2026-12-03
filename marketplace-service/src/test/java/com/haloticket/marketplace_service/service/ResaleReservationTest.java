package com.haloticket.marketplace_service.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.marketplace_service.client.EventServiceClient;
import com.haloticket.marketplace_service.client.TicketServiceClient;
import com.haloticket.marketplace_service.client.UserServiceClient;
import com.haloticket.marketplace_service.entity.MarketplaceTransaction;
import com.haloticket.marketplace_service.entity.TicketListing;
import com.haloticket.marketplace_service.entity.TicketMemberSnapshot;
import com.haloticket.marketplace_service.enums.ListingStatus;
import com.haloticket.marketplace_service.enums.MarketplaceTransactionStatus;
import com.haloticket.marketplace_service.repository.*;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ResaleReservationTest {
    @Test
    void paymentFailureReleasesReservationWithoutChangingTicketLock() {
        TicketListingRepository listings = mock(TicketListingRepository.class);
        MarketplaceTransactionRepository transactions = mock(MarketplaceTransactionRepository.class);
        TicketListing listing = listing("seller-1", ListingStatus.RESERVED);
        listing.setReservedBy("buyer-1");
        MarketplaceTransaction transaction = MarketplaceTransaction.builder().id("tx-1").ticketListing(listing)
                .buyerId("buyer-1").status(MarketplaceTransactionStatus.PAYMENT_PROCESSING).build();
        when(transactions.findById("tx-1")).thenReturn(Optional.of(transaction));
        when(listings.findByIdForUpdate("listing-1")).thenReturn(Optional.of(listing));

        service(listings, transactions).paymentFailed("tx-1");

        assertThat(transaction.getStatus()).isEqualTo(MarketplaceTransactionStatus.CANCELLED);
        assertThat(listing.getStatus()).isEqualTo(ListingStatus.ACTIVE);
        assertThat(listing.getReservedBy()).isNull();
    }
    @Test
    void retailSubsetPersistsExactIdsAndMultipliesUnitPrice() {
        TicketListingRepository listings = mock(TicketListingRepository.class);
        MarketplaceTransactionRepository transactions = mock(MarketplaceTransactionRepository.class);
        TicketListing listing = listing("seller-1", ListingStatus.ACTIVE);
        listing.setMembers(List.of(member("t1"), member("t2"), member("t3")));
        listing.setQuantity(3);
        when(listings.findByIdForUpdate("listing-1")).thenReturn(Optional.of(listing));
        when(transactions.save(any())).thenAnswer(inv -> inv.getArgument(0));

        var response = service(listings, transactions).reserveListing("buyer-1", "subset-key", "listing-1", List.of("t1", "t3"));

        assertThat(response.ticketIds()).containsExactly("t1", "t3");
        assertThat(response.quantity()).isEqualTo(2);
        assertThat(response.amount()).isEqualByComparingTo("240000");
        verify(transactions).save(argThat(tx -> tx.getTicketIds().equals(java.util.Set.of("t1", "t3"))));
    }

    @Test
    void nonRetailRejectsPartialSelectionBeforeReservation() {
        TicketListingRepository listings = mock(TicketListingRepository.class);
        MarketplaceTransactionRepository transactions = mock(MarketplaceTransactionRepository.class);
        TicketListing listing = listing("seller-1", ListingStatus.ACTIVE);
        listing.setMembers(List.of(member("t1"), member("t2")));
        listing.setAllowRetail(false);
        when(listings.findByIdForUpdate("listing-1")).thenReturn(Optional.of(listing));

        assertThatThrownBy(() -> service(listings, transactions).reserveListing("buyer-1", "subset-key", "listing-1", List.of("t1")))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("TICKET_SELECTION_NOT_AVAILABLE");
        verify(transactions, never()).save(any());
        assertThat(listing.getStatus()).isEqualTo(ListingStatus.ACTIVE);
    }

    private static TicketMemberSnapshot member(String id) { return new TicketMemberSnapshot(id, "type", "show", "VIP", null, null, null, new BigDecimal("100000"), false); }
    @Test
    void reservesAnActiveListingForTheBuyerAndCreatesPendingTransaction() {
        TicketListingRepository listings = mock(TicketListingRepository.class);
        MarketplaceTransactionRepository transactions = mock(MarketplaceTransactionRepository.class);
        TicketListing listing = listing("seller-1", ListingStatus.ACTIVE);
        when(listings.findByIdForUpdate("listing-1")).thenReturn(Optional.of(listing));
        when(transactions.findByPaymentReference("reserve-key")).thenReturn(Optional.empty());
        when(transactions.save(any())).thenAnswer(invocation -> {
            MarketplaceTransaction transaction = invocation.getArgument(0);
            transaction.setId("transaction-1");
            return transaction;
        });

        var result = service(listings, transactions).reserveListing("buyer-1", "reserve-key", "listing-1");

        assertThat(listing.getStatus()).isEqualTo(ListingStatus.RESERVED);
        assertThat(listing.getReservedBy()).isEqualTo("buyer-1");
        assertThat(listing.getReservedUntil()).isNotNull();
        assertThat(result.transactionId()).isEqualTo("transaction-1");
        assertThat(result.status()).isEqualTo(MarketplaceTransactionStatus.PENDING_PAYMENT);
    }

    @Test
    void preventsSellerFromBuyingTheirOwnListing() {
        TicketListingRepository listings = mock(TicketListingRepository.class);
        when(listings.findByIdForUpdate("listing-1")).thenReturn(Optional.of(listing("seller-1", ListingStatus.ACTIVE)));

        assertThatThrownBy(() -> service(listings, mock(MarketplaceTransactionRepository.class))
                .reserveListing("seller-1", "reserve-key", "listing-1"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("BUYER_IS_SELLER");
    }

    @Test
    void rejectsAListingAlreadyReservedByAnotherBuyer() {
        TicketListingRepository listings = mock(TicketListingRepository.class);
        TicketListing listing = listing("seller-1", ListingStatus.RESERVED);
        listing.setReservedBy("buyer-2");
        when(listings.findByIdForUpdate("listing-1")).thenReturn(Optional.of(listing));

        assertThatThrownBy(() -> service(listings, mock(MarketplaceTransactionRepository.class))
                .reserveListing("buyer-1", "reserve-key", "listing-1"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("LISTING_NOT_AVAILABLE");
    }

    @Test
    void returnsTheBuyersExistingReservationWhenCheckoutIsRetried() {
        TicketListingRepository listings = mock(TicketListingRepository.class);
        MarketplaceTransactionRepository transactions = mock(MarketplaceTransactionRepository.class);
        TicketListing listing = listing("seller-1", ListingStatus.RESERVED);
        listing.setReservedBy("buyer-1");
        listing.setReservedUntil(Instant.now().plusSeconds(300));
        MarketplaceTransaction transaction = MarketplaceTransaction.builder().id("transaction-1")
                .ticketListing(listing).buyerId("buyer-1").sellerId("seller-1")
                .amount(listing.getPrice()).currency("VND")
                .status(MarketplaceTransactionStatus.PENDING_PAYMENT)
                .reservationExpiresAt(listing.getReservedUntil()).build();
        when(listings.findByIdForUpdate("listing-1")).thenReturn(Optional.of(listing));
        when(transactions.findFirstByTicketListing_IdAndBuyerIdAndStatusIn(eq("listing-1"), eq("buyer-1"), any()))
                .thenReturn(Optional.of(transaction));

        EventTransferPolicyService gate = mock(EventTransferPolicyService.class);
        var result = service(listings, transactions, gate).reserveListing("buyer-1", "new-browser-key", "listing-1");

        assertThat(result.transactionId()).isEqualTo("transaction-1");
        verify(transactions, never()).save(any());
        verifyNoInteractions(gate);
    }

    @Test
    void releasesAnExpiredReservationBackToTheMarketplace() {
        TicketListingRepository listings = mock(TicketListingRepository.class);
        MarketplaceTransactionRepository transactions = mock(MarketplaceTransactionRepository.class);
        TicketListing listing = listing("seller-1", ListingStatus.RESERVED);
        listing.setReservedBy("buyer-1");
        listing.setReservedUntil(Instant.now().minusSeconds(1));
        MarketplaceTransaction transaction = MarketplaceTransaction.builder().ticketListing(listing)
                .buyerId("buyer-1").sellerId("seller-1").amount(listing.getPrice())
                .status(MarketplaceTransactionStatus.PENDING_PAYMENT).build();
        when(listings.findByStatusAndReservedUntilBefore(eq(ListingStatus.RESERVED), any())).thenReturn(List.of(listing));
        when(listings.findByIdForUpdate("listing-1")).thenReturn(Optional.of(listing));
        when(transactions.findByTicketListing_IdAndStatus("listing-1", MarketplaceTransactionStatus.PENDING_PAYMENT))
                .thenReturn(Optional.of(transaction));

        service(listings, transactions).expireReservations();

        assertThat(listing.getStatus()).isEqualTo(ListingStatus.ACTIVE);
        assertThat(listing.getReservedBy()).isNull();
        assertThat(transaction.getStatus()).isEqualTo(MarketplaceTransactionStatus.EXPIRED);
    }

    private MarketplaceTransaction processingReservation(TicketListingRepository listings, MarketplaceTransactionRepository transactions,
                                                          TicketListing listing, Instant reservationExpiresAt) {
        listing.setReservedBy("buyer-1");
        listing.setReservedUntil(reservationExpiresAt);
        MarketplaceTransaction transaction = MarketplaceTransaction.builder().ticketListing(listing)
                .buyerId("buyer-1").sellerId("seller-1").amount(listing.getPrice()).reservationExpiresAt(reservationExpiresAt)
                .status(MarketplaceTransactionStatus.PAYMENT_PROCESSING).build();
        when(listings.findByStatusAndReservedUntilBefore(eq(ListingStatus.RESERVED), any())).thenReturn(List.of(listing));
        when(listings.findByIdForUpdate("listing-1")).thenReturn(Optional.of(listing));
        when(transactions.findByTicketListing_IdAndStatus("listing-1", MarketplaceTransactionStatus.PAYMENT_PROCESSING))
                .thenReturn(Optional.of(transaction));
        return transaction;
    }

    @Test
    void abandonedPaymentIsReleasedOnceTheGracePeriodIsOver() {
        TicketListingRepository listings = mock(TicketListingRepository.class);
        MarketplaceTransactionRepository transactions = mock(MarketplaceTransactionRepository.class);
        TicketListing listing = listing("seller-1", ListingStatus.RESERVED);
        MarketplaceTransaction transaction = processingReservation(listings, transactions, listing,
                Instant.now().minus(TicketListingService.PAYMENT_PROCESSING_GRACE).minusSeconds(60));

        service(listings, transactions).expireReservations();

        assertThat(listing.getStatus()).isEqualTo(ListingStatus.ACTIVE);
        assertThat(listing.getReservedBy()).isNull();
        assertThat(transaction.getStatus()).isEqualTo(MarketplaceTransactionStatus.EXPIRED);
    }

    @Test
    void paymentInProgressIsNotReleasedDuringTheGracePeriod() {
        TicketListingRepository listings = mock(TicketListingRepository.class);
        MarketplaceTransactionRepository transactions = mock(MarketplaceTransactionRepository.class);
        TicketListing listing = listing("seller-1", ListingStatus.RESERVED);
        MarketplaceTransaction transaction = processingReservation(listings, transactions, listing, Instant.now().minusSeconds(60));

        service(listings, transactions).expireReservations();

        assertThat(listing.getStatus()).isEqualTo(ListingStatus.RESERVED);
        assertThat(listing.getReservedBy()).isEqualTo("buyer-1");
        assertThat(transaction.getStatus()).isEqualTo(MarketplaceTransactionStatus.PAYMENT_PROCESSING);
    }

    private static TicketListingService service(TicketListingRepository listings, MarketplaceTransactionRepository transactions) {
        return service(listings, transactions, mock(EventTransferPolicyService.class));
    }

    private static TicketListingService service(TicketListingRepository listings, MarketplaceTransactionRepository transactions,
                                                EventTransferPolicyService gate) {
        return new TicketListingService(listings, mock(MarketplaceSagaRepository.class), mock(OutboxEventRepository.class),
                mock(TicketTransferRepository.class), transactions, mock(TicketServiceClient.class),
                mock(EventServiceClient.class), mock(UserServiceClient.class), new ObjectMapper(),
                gate);
    }

    private static TicketListing listing(String sellerId, ListingStatus status) {
        TicketListing listing = TicketListing.builder().ticketId("ticket-1").sellerId(sellerId)
                .price(new BigDecimal("120000")).status(status).sagaId("saga-1").build();
        listing.setId("listing-1");
        listing.setPublishedAt(Instant.now().minusSeconds(60));
        return listing;
    }
}
