package com.haloticket.payment_service.service;

import com.haloticket.payment_service.client.CassoClient;
import com.haloticket.payment_service.client.UserServiceClient;
import com.haloticket.payment_service.dto.response.OrganizerEligibilityResponse;
import com.haloticket.payment_service.entity.OrganizerPayoutAccount;
import com.haloticket.payment_service.repository.OrganizerPayoutAccountRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionOperations;
import java.util.Optional;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class CassoVerificationTest {
    final UserServiceClient users = mock(UserServiceClient.class);
    final CassoClient client = mock(CassoClient.class);
    final OrganizerPayoutAccountRepository accounts = mock(OrganizerPayoutAccountRepository.class);
    final CassoVerification service = new CassoVerification(users, accounts, client, TransactionOperations.withoutTransaction(), mock(jakarta.persistence.EntityManager.class));
    final OrganizerPayoutAccount account = OrganizerPayoutAccount.builder().organizerUserId("u").businessType("individual")
            .accountNumber("0123456789").bankName("VietinBank").accountHolder("DANG VAN AN")
            .isVerified(false).identityVersion(1L).accountVersion(3L).build();

    @BeforeEach void setup() {
        when(users.getOrganizerEligibility("auth")).thenReturn(new OrganizerEligibilityResponse(true,"u",1L,null));
        when(users.getIdentity("auth")).thenReturn(new UserServiceClient.Identity("APPROVED", " Đặng  Văn An ", 1L));
        when(accounts.findByOrganizerUserId("u")).thenReturn(Optional.of(account));
        when(accounts.findForUpdate("u")).thenReturn(Optional.of(account));
        when(client.lookup(970415,"0123456789")).thenReturn("DANG VAN AN");
    }

    @Test void exactMatchOnlyOnce() {
        service.verify("auth");
        service.verify("auth");
        assertThat(account.getIsVerified()).isTrue();
        assertThat(account.getVerificationReference()).startsWith("CASSO:");
        verify(client).lookup(970415,"0123456789");
        verify(accounts).save(account);
    }

    @Test void wrongDeclarationDoesNotConsumeQuota() {
        account.setAccountHolder("DANG VAN ANH");
        assertThatThrownBy(() -> service.verify("auth")).hasMessageContaining("CCCD");
        verifyNoInteractions(client);
    }

    @Test void wrongBankOwnerAndCooldown() {
        when(client.lookup(anyInt(),anyString())).thenReturn("DANG VAN ANH");
        assertThatThrownBy(() -> service.verify("auth")).hasMessageContaining("khớp");
        assertThatThrownBy(() -> service.verify("auth")).hasMessageContaining("429");
        verify(client).lookup(anyInt(),anyString());
        verify(accounts,never()).save(any());
    }

    @Test void staleAccountCannotBeVerified() {
        when(client.lookup(anyInt(),anyString())).thenAnswer(call -> {
            account.setAccountVersion(4L);
            return "DANG VAN AN";
        });
        assertThatThrownBy(() -> service.verify("auth")).hasMessageContaining("409");
        verify(accounts,never()).save(any());
    }

    @Test void missingIdentity() {
        when(users.getOrganizerEligibility("auth")).thenReturn(new OrganizerEligibilityResponse(false,"u",null,null));
        assertThatThrownBy(() -> service.verify("auth")).hasMessageContaining("CCCD");
        verifyNoInteractions(accounts,client);
    }
}
