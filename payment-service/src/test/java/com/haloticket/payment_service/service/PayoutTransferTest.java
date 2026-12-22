package com.haloticket.payment_service.service;

import com.haloticket.payment_service.entity.*;
import com.haloticket.payment_service.enums.*;
import com.haloticket.payment_service.repository.*;
import com.haloticket.payment_service.service.impl.PayoutServiceImpl;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.server.ResponseStatusException;

import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PayoutTransferTest {
    private final PayoutRepository payouts = mock(PayoutRepository.class);
    private final OrganizerPayoutAccountRepository accounts = mock(OrganizerPayoutAccountRepository.class);
    private final OutboxEventRepository outbox = mock(OutboxEventRepository.class);
    private final PayoutService service = new PayoutServiceImpl(payouts, null, accounts, null, null, null, outbox, null);
    private final String id = "ab012345-1234-4abc-a123-000000000001";
    private final Payout payout = Payout.builder().id(id).organizerUserId("org").eventId("event")
            .bankNameSnapshot("VietinBank").accountNumberSnapshot("0123456789").accountHolderSnapshot("NGUYEN A")
            .accountVersion(3L).requestedAmountVnd(7695000L).netAmount(8100000D).status(PayoutStatus.APPROVED).build();
    private final OrganizerPayoutAccount account = OrganizerPayoutAccount.builder().organizerUserId("org")
            .bankName("VietinBank").accountHolder("NGUYEN A").accountNumber("0123456789").accountVersion(3L)
            .verificationStatus(PayoutAccountVerificationStatus.VERIFIED).isVerified(true).verificationReference("bank-ref").build();

    PayoutTransferTest() {
        when(payouts.findForUpdate(id)).thenReturn(Optional.of(payout));
        when(accounts.findForUpdate("org")).thenReturn(Optional.of(account));
        when(payouts.save(payout)).thenReturn(payout);
    }

    @Test void onlyApprovedVerifiedSnapshotCanProduceQr() throws Exception {
        var qr = service.transferQr(id);
        assertThat(qr.amount()).isEqualTo(7695000L);
        var image = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(java.util.Base64.getDecoder().decode(qr.png())));
        var source = new com.google.zxing.client.j2se.BufferedImageLuminanceSource(image);
        var bitmap = new com.google.zxing.BinaryBitmap(new com.google.zxing.common.HybridBinarizer(source));
        var decoded = new com.google.zxing.qrcode.QRCodeReader().decode(bitmap).getText();
        assertThat(decoded).isEqualTo("00020101021238540010A00000072701240006970415011001234567890208QRIBFTTA"
                + "5303704540776950005802VN62290825HALO AB01234512344ABCA1236304D144");
        verify(payouts, never()).save(any());
        verifyNoInteractions(outbox);
        account.setAccountNumber("0123456799");
        assertThatThrownBy(() -> service.transferQr(id)).isInstanceOf(ResponseStatusException.class);
        account.setAccountNumber("0123456789");
        account.setIsVerified(false);
        assertThatThrownBy(() -> service.transferQr(id)).isInstanceOf(ResponseStatusException.class);
        account.setIsVerified(true);
        payout.setStatus(PayoutStatus.COMPLETED);
        assertThatThrownBy(() -> service.transferQr(id)).isInstanceOf(ResponseStatusException.class);
    }

    @Test void approvalQueuesOneStatusWithoutBankDetails() {
        payout.setStatus(PayoutStatus.PENDING);
        service.approvePayout(id);
        assertThatThrownBy(() -> service.approvePayout(id)).isInstanceOf(ResponseStatusException.class);
        var captured = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outbox).save(captured.capture());
        assertThat(captured.getValue().getPayload()).contains(id, "APPROVED", "7695000", "org")
                .doesNotContain("0123456789", "NGUYEN A", "bank-ref");
    }
}
