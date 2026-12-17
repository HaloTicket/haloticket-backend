package com.haloticket.event_service.event.service;

import com.haloticket.event_service.event.entity.SaleReminder;
import com.haloticket.event_service.event.repository.SaleReminderRepository;
import com.haloticket.event_service.interaction.service.InteractionNotificationService;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class SaleReminderTest {
    @Test void warnsOnceAndRequiresConfirmedOpening() {
        var repo = mock(SaleReminderRepository.class);
        var outbox = mock(InteractionNotificationService.class);
        var service = new SaleReminders(repo, null, outbox, null);
        var start = Instant.parse("2026-12-23T10:30:00Z");
        var r = new SaleReminder("e","u",start,start.minusSeconds(1200));
        var upcoming = new SaleWindow("e","Show",null,null,null,start,null,null,false,start);
        service.deliver(r,upcoming,start.minusSeconds(901));
        verifyNoInteractions(outbox);
        assertEquals(start.minusSeconds(900), r.getCheckAt());
        service.deliver(r,upcoming,start.minusSeconds(900));
        service.deliver(r,upcoming,start.minusSeconds(300));
        verify(outbox).notifySaleOpening("u","e","Show",start,false);
        verifyNoMoreInteractions(outbox);
        service.deliver(r,new SaleWindow("e","Show",null,null,null,start,null,100d,true,null),start);
        verify(outbox).notifySaleOpening("u","e","Show",start,true);
        verify(repo).delete(r);
    }

    @Test void rechecksCancellationBeforeDelivery() {
        var repo = mock(SaleReminderRepository.class);
        var catalog = mock(SaleCatalog.class);
        var outbox = mock(InteractionNotificationService.class);
        var tx = mock(org.springframework.transaction.support.TransactionTemplate.class);
        doAnswer(call -> {
            ((java.util.function.Consumer<?>)call.getArgument(0)).accept(null);
            return null;
        }).when(tx).executeWithoutResult(any());
        var r = new SaleReminder("e","u",Instant.now(),Instant.EPOCH);
        when(repo.findTop200ByCheckAtLessThanEqualOrderByCheckAtAsc(any())).thenReturn(List.of(r));
        when(catalog.lookup(any())).thenReturn(List.of(new SaleWindow("e","Show",null,null,null,Instant.now(),null,10d,true,null)));
        new SaleReminders(repo,catalog,outbox,tx).sendDue();
        verify(repo).findOneById(r.getId());
        verifyNoInteractions(outbox);
    }
}
