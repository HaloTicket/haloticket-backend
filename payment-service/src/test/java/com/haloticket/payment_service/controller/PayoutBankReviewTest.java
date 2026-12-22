package com.haloticket.payment_service.controller;

import com.haloticket.payment_service.dto.response.PayoutResponse;
import com.haloticket.payment_service.entity.OrganizerPayoutAccount;
import com.haloticket.payment_service.entity.Payout;
import com.haloticket.payment_service.enums.PayoutStatus;
import com.haloticket.payment_service.repository.OrganizerPayoutAccountRepository;
import com.haloticket.payment_service.repository.PayoutRepository;
import com.haloticket.payment_service.service.PayoutService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PayoutBankReviewTest {
    private final PayoutService service = mock(PayoutService.class);
    private final OrganizerPayoutAccountRepository accounts = mock(OrganizerPayoutAccountRepository.class);
    private final PayoutRepository requests = mock(PayoutRepository.class);
    private final PayoutController controller = new PayoutController(service, null, accounts, requests, null);
    private final Jwt admin = Jwt.withTokenValue("test").header("alg","none").subject("admin").build();
    private final Map<String,String> evidence = Map.of("payoutId", "p", "verificationReference", "test-reference");
    private final OrganizerPayoutAccount bank = OrganizerPayoutAccount.builder().organizerUserId("owner").accountVersion(3L)
            .accountHolder("Name").bankName("Bank").accountNumber("1234567890").isVerified(false).build();

    @BeforeEach void setup() {
        var request = Payout.builder().id("p").organizerUserId("owner").status(PayoutStatus.PENDING)
                .accountVersion(3L).bankNameSnapshot("Bank").accountHolderSnapshot("Name")
                .accountNumberSnapshot("1234567890").build();
        when(service.getAdminPayout("p", "auth")).thenReturn(PayoutResponse.builder()
                .id("p").organizerUserId("owner").status(PayoutStatus.PENDING).build());
        when(requests.findById("p")).thenReturn(Optional.of(request));
        when(requests.findForUpdate("p")).thenReturn(Optional.of(request));
        when(accounts.findByOrganizerUserId("owner")).thenReturn(Optional.of(bank));
        when(accounts.findForUpdate("owner")).thenReturn(Optional.of(bank));
    }

    @Test void reviewUnlocksApprovalWithoutApproving() {
        assertThat(controller.getAdminDetail("p","auth").getBody().allowedActions())
                .contains("VERIFY_ACCOUNT","REJECT").doesNotContain("APPROVE");
        assertThat(controller.verifyOrganizerPayoutAccount("owner",admin,evidence).getStatusCode().value()).isEqualTo(204);
        assertThat(bank.getVerifiedBy()).isEqualTo("admin");
        assertThat(controller.getAdminDetail("p","auth").getBody().allowedActions())
                .contains("APPROVE").doesNotContain("VERIFY_ACCOUNT");
        verify(service,never()).approvePayout(anyString());
    }

    @Test void wrongOwnerOrReplacedBankCannotBeVerified() {
        assertThatThrownBy(() -> controller.verifyOrganizerPayoutAccount("other",admin,evidence))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("404");
        bank.setAccountVersion(4L);
        assertThat(controller.verifyOrganizerPayoutAccount("owner",admin,evidence).getStatusCode().value()).isEqualTo(409);
        assertThat(controller.getAdminDetail("p","auth").getBody().allowedActions())
                .contains("REJECT").doesNotContain("VERIFY_ACCOUNT","APPROVE");
        verify(accounts, never()).save(any());
    }
}
