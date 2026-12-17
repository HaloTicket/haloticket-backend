package com.haloticket.event_service.event.service;

import com.haloticket.event_service.event.entity.SaleReminder;
import com.haloticket.event_service.event.repository.SaleReminderRepository;
import com.haloticket.event_service.interaction.service.InteractionNotificationService;
import java.time.Instant;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@RequiredArgsConstructor
public class SaleReminders {
    private final SaleReminderRepository reminders;
    private final SaleCatalog catalog;
    private final InteractionNotificationService notifications;
    private final TransactionTemplate transactions;

    @Scheduled(fixedDelayString = "${haloticket.sales.poll-ms:10000}")
    public void sendDue() {
        var now = Instant.now();
        var due = reminders.findTop200ByCheckAtLessThanEqualOrderByCheckAtAsc(now);
        if (due.isEmpty()) return;
        var ids = due.stream().map(SaleReminder::getEventId).distinct().toList();
        var windows = catalog.lookup(ids).stream().collect(Collectors.toMap(SaleWindow::id, Function.identity()));
        for (var row : due) {
            // Re-read after the network call so a cancellation or another scheduler wins.
            transactions.executeWithoutResult(tx -> reminders.findOneById(row.getId())
                .filter(r -> !r.getCheckAt().isAfter(now))
                .ifPresent(r -> deliver(r, windows.get(r.getEventId()), now)));
        }
    }

    void deliver(SaleReminder r, SaleWindow sale, Instant now) {
        if (sale == null) {
            reminders.delete(r);
            return;
        }
        if (sale.open()) {
            notifications.notifySaleOpening(r.getUserId(), sale.id(), sale.title(), sale.opensAt(), true);
            reminders.delete(r);
            return;
        }
        if (!sale.opensAt().equals(r.getOpensAt())) {
            r.setOpensAt(sale.opensAt());
            r.setWarned(false);
        }
        var warnAt = sale.opensAt().minusSeconds(900);
        if (!r.isWarned() && !now.isBefore(warnAt)) {
            notifications.notifySaleOpening(r.getUserId(), sale.id(), sale.title(), sale.opensAt(), false);
            r.setWarned(true);
        }
        var next = r.isWarned() ? sale.opensAt() : warnAt;
        r.setCheckAt(next.isBefore(now.plusSeconds(300)) ? next : now.plusSeconds(300));
    }
}
