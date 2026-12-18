package com.haloticket.event_service.event.service;

import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.shared.client.TicketServiceClient;
import com.haloticket.event_service.shared.client.TicketServiceClient.SaleTier;
import java.time.*;
import java.util.*;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class SaleCatalog {
    private final EventRepository events;
    private final TicketServiceClient tickets;
    @Value("${haloticket.sales.recent-days:7}") private int recentDays;
    @Value("${HALOTICKET_SALES_HIDDEN_UPCOMING_IDS:}") private Set<String> hiddenUpcomingIds = Set.of();

    public record Feed(Instant serverTime, List<SaleWindow> upcoming, List<SaleWindow> recent, Instant refreshAt) {}

    public Feed feed() {
        var now = Instant.now();
        var candidates = events.findSaleCandidates(LocalDateTime.ofInstant(now, SaleWindow.ZONE));
        var items = resolve(candidates, now);
        var duration = Duration.ofDays(Math.max(1, recentDays));
        var upcoming = items.stream()
            .filter(s -> !s.open() && !hiddenUpcomingIds.contains(s.id()))
            .sorted(Comparator.comparing(SaleWindow::opensAt)).toList();
        var recent = items.stream().filter(s -> s.open() && s.opensAt() != null && s.opensAt().plus(duration).isAfter(now))
            .sorted(Comparator.comparing(SaleWindow::opensAt).reversed()).toList();
        var refresh = items.stream().map(SaleWindow::nextChange).filter(Objects::nonNull).min(Instant::compareTo).orElse(null);
        if (!recent.isEmpty()) {
            var expiry = recent.get(recent.size()-1).opensAt().plus(duration);
            if (refresh == null || expiry.isBefore(refresh)) refresh = expiry;
        }
        return new Feed(now, upcoming, recent, refresh);
    }

    public List<SaleWindow> lookup(Collection<String> ids) {
        return resolve(events.findByIdInWithShowtimes(ids), Instant.now());
    }

    private List<SaleWindow> resolve(List<Event> candidates, Instant now) {
        var visible = candidates.stream().filter(SaleWindow::eligible).toList();
        List<SaleWindow> result = new ArrayList<>();
        for (int i = 0; i < visible.size(); i += 200) {
            var batch = visible.subList(i, Math.min(visible.size(),i+200));
            var tiers = tickets.saleWindows(batch.stream().map(Event::getId).toList()).stream()
                .collect(Collectors.groupingBy(SaleTier::eventId));
            for (var event : batch) {
                var sale = SaleWindow.resolve(event, tiers.getOrDefault(event.getId(), List.of()), now);
                if (sale != null) result.add(sale);
            }
        }
        return result;
    }
}
