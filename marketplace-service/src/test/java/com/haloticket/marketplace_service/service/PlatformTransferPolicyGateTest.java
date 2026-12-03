package com.haloticket.marketplace_service.service;

import com.haloticket.marketplace_service.client.EventServiceClient;
import com.haloticket.marketplace_service.client.EventServiceClient.PlatformTransferPolicy;
import com.haloticket.marketplace_service.client.EventServiceClient.ResalePolicyResponse;
import com.haloticket.marketplace_service.entity.TicketListing;
import com.haloticket.marketplace_service.entity.TicketMemberSnapshot;
import com.haloticket.marketplace_service.entity.TicketTransfer;
import com.haloticket.marketplace_service.repository.EventTransferPolicyStateRepository;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PlatformTransferPolicyGateTest {
    private final EventServiceClient events = mock(EventServiceClient.class);
    private final EventTransferPolicyService gate = new EventTransferPolicyService(
            mock(EventTransferPolicyStateRepository.class), events);

    @Test
    void narrowedPriceRangeBlocksAnExistingListingBeforeNewReservation() {
        when(events.getPlatformTransferPolicy()).thenReturn(policy(true, true));
        when(events.getPublicResalePolicy("event")).thenReturn(new ResalePolicyResponse(
                true, amount(90), amount(110), null, null, 1L, amount(4), false, null, "ALL", Set.of()));
        var listing = TicketListing.builder().eventId("event").price(amount(111)).serviceFeePercent(amount(4)).build();
        var ticket = new TicketMemberSnapshot("ticket", null, null, null, null, null, null, amount(100), false);

        assertThatThrownBy(() -> gate.requireNewResalePurchaseAllowed(listing, List.of(ticket)))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("LISTING_POLICY_CHANGED");
        listing.setPrice(amount(110));
        gate.requireNewResalePurchaseAllowed(listing, List.of(ticket));
    }

    @Test
    void settingsRequireUpdateForNewGiftsButPendingInvitationsCanUseStricterLimits() {
        when(events.getPlatformTransferPolicy()).thenReturn(policy(true, true));

        assertThatThrownBy(() -> gate.requireNewGiftAllowed(false, 0))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("PLATFORM_GIFT_POLICY_UPDATE_REQUIRED");
        var invitation = TicketTransfer.builder().requireEkyc(false).maxGiftCount(0).build();
        gate.applyCurrentGiftLimits(invitation);

        assertThat(invitation.isRequireEkyc()).isTrue();
        assertThat(invitation.getMaxGiftCount()).isEqualTo(3);
    }

    @Test
    void doesNotAllowNewTransfersWhenThePlatformPolicyCannotBeRead() {
        when(events.getPlatformTransferPolicy()).thenThrow(new IllegalStateException("offline"));
        assertThatThrownBy(() -> gate.requireNewGiftAllowed(true, 2))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("POLICY_SERVICE_UNAVAILABLE");
    }

    private PlatformTransferPolicy policy(boolean resale, boolean gift) {
        return new PlatformTransferPolicy(1, resale, amount(80), amount(120), amount(5), gift, true, 3);
    }

    private BigDecimal amount(int value) {
        return BigDecimal.valueOf(value);
    }
}
