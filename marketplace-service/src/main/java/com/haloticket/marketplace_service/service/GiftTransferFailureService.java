package com.haloticket.marketplace_service.service;

import com.haloticket.marketplace_service.enums.SagaState;
import com.haloticket.marketplace_service.enums.TransferStatus;
import com.haloticket.marketplace_service.enums.TransferType;
import com.haloticket.marketplace_service.repository.MarketplaceSagaRepository;
import com.haloticket.marketplace_service.repository.TicketTransferRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class GiftTransferFailureService {
    public static final String REJECTED = "TICKET_TRANSFER_REJECTED";

    private final MarketplaceSagaRepository sagas;
    private final TicketTransferRepository gifts;
    private final TicketListingService workflow;

    @Transactional
    public void handle(String sagaId) {
        var saga = sagas.findByIdForUpdate(sagaId).orElse(null);
        if (saga == null || !"GIFT_TRANSFER".equals(saga.getType()) || saga.getState() != SagaState.WAITING_TRANSFER) return;
        gifts.findBySagaIdForUpdate(sagaId).filter(gift -> gift.getType() == TransferType.GIFT
                && gift.getStatus() == TransferStatus.PENDING).ifPresent(gift -> {
            gift.setCancellationReason(REJECTED);
            gifts.save(gift);
            workflow.requestRelease(sagaId, REJECTED);
        });
    }
}
