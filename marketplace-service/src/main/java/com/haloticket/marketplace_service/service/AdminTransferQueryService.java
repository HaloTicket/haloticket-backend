package com.haloticket.marketplace_service.service;

import com.haloticket.marketplace_service.client.AdminTransferDirectoryClient;
import com.haloticket.marketplace_service.client.AdminTransferDirectoryClient.Event;
import com.haloticket.marketplace_service.client.AdminTransferUserClient;
import com.haloticket.marketplace_service.client.AdminTransferPaymentClient;
import com.haloticket.marketplace_service.client.AdminTransferTicketClient;
import com.haloticket.marketplace_service.client.UserServiceClient;
import com.haloticket.marketplace_service.dto.AdminTransferDtos.*;
import com.haloticket.marketplace_service.entity.*;
import com.haloticket.marketplace_service.enums.*;
import com.haloticket.marketplace_service.repository.*;
import feign.FeignException;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.Path;
import jakarta.persistence.criteria.Predicate;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

import static com.haloticket.marketplace_service.service.AdminTransferModerationService.*;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AdminTransferQueryService {
    private static final ZoneId REPORT_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final Sort NEWEST = Sort.by(Sort.Direction.DESC, "createdAt", "id");
    private static final String EXPIRED = "EXPIRED";
    private static final String FAILED = "FAILED";
    private static final String EXPIRED_REASON = "SAGA_EXPIRED";
    private static final String OPEN = "OPEN";

    private final TicketListingRepository listings;
    private final TicketTransferRepository transfers;
    private final MarketplaceTransactionRepository transactions;
    private final MarketplaceSagaRepository sagas;
    private final AdminTransferAuditRepository audit;
    private final AdminTransferDirectoryClient events;
    private final AdminTransferUserClient users;
    private final AdminTransferPaymentClient payments;
    private final AdminTransferTicketClient ticketDirectory;
    private final SellerSettlementRepository settlements;
    private final AdminTransferModerationService moderation;

    @org.springframework.beans.factory.annotation.Value("${transfer.internal-token:${TRANSFER_INTERNAL_TOKEN:}}")
    private String ticketServiceToken;

    public Results<Listing> listings(Filter filter, int page, int size, String token) {
        validate(filter);
        Directory directory = directory(token);
        Set<String> names = subjects(token, filter.q());
        Specification<TicketListing> base = (root, query, cb) -> {
            List<Predicate> terms = scope(root, cb, filter, directory);
            addDateRange(terms, cb, root.get("createdAt"), filter.from(), filter.to());
            if (present(filter.ticketType())) terms.add(like(cb, root.get("ticketTypeNameSnapshot"), filter.ticketType()));
            if (filter.minPrice() != null) terms.add(cb.ge(root.get("price"), filter.minPrice()));
            if (filter.maxPrice() != null) terms.add(cb.le(root.get("price"), filter.maxPrice()));
            if (present(filter.q())) {
                terms.add(cb.or(like(cb, root.get("id"), filter.q()), like(cb, root.get("ticketId"), filter.q()),
                        root.get("sellerId").in(names), directory.searchEvent(root.get("eventId"), filter.q()),
                        matchingMember(root, query, cb, filter.q())));
            }
            return cb.and(terms.toArray(Predicate[]::new));
        };
        var counts = new LinkedHashMap<String, Long>();
        counts.put("ALL", listings.count(base));
        for (ListingStatus status : ListingStatus.values()) {
            counts.put(status.name(), listings.count(base.and(listingStatus(status))));
        }
        if (!all(filter.status())) {
            ListingStatus status = enumValue(ListingStatus.class, filter.status());
            base = base.and(listingStatus(status));
        }
        var rows = listings.findAll(base, pageable(page, size));
        return new Results<>(copyPage(rows.map(row -> listing(row, directory, false))), counts,
                directory.organizers(), directory.eventOptions(filter.organizerId()));
    }

    public Results<Gift> gifts(Filter filter, int page, int size, String token) {
        validate(filter);
        Directory directory = directory(token);
        Set<String> names = subjects(token, filter.q());
        Specification<TicketTransfer> base = (root, query, cb) -> {
            List<Predicate> terms = scope(root, cb, filter, directory);
            terms.add(cb.equal(root.get("type"), TransferType.GIFT));
            addDateRange(terms, cb, root.get("createdAt"), filter.from(), filter.to());
            if (present(filter.ticketType())) terms.add(like(cb, root.get("ticketTypeName"), filter.ticketType()));
            if (filter.recipientVerified() != null) terms.add(cb.equal(root.get("recipientEkycVerified"), filter.recipientVerified()));
            if (present(filter.q())) {
                terms.add(cb.or(like(cb, root.get("sagaId"), filter.q()), like(cb, root.get("id"), filter.q()),
                        like(cb, root.get("ticketId"), filter.q()),
                        root.get("fromUserId").in(names), root.get("toUserId").in(names),
                        directory.searchEvent(root.get("eventId"), filter.q()), matchingMember(root, query, cb, filter.q())));
            }
            return cb.and(terms.toArray(Predicate[]::new));
        };
        var counts = new LinkedHashMap<String, Long>();
        counts.put("ALL", transfers.count(base));
        for (String status : List.of("PENDING", "COMPLETED", "CANCELLED", EXPIRED, FAILED)) {
            counts.put(status, transfers.count(base.and(giftStatus(status))));
        }
        if (!all(filter.status())) base = base.and(giftStatus(filter.status()));
        var rows = transfers.findAll(base, pageable(page, size));
        return new Results<>(copyPage(rows.map(row -> gift(row, directory, false))), counts,
                directory.organizers(), directory.eventOptions(filter.organizerId()));
    }

    public Listing listing(String id, String token) {
        return listing(listings.findById(id).orElseThrow(AdminTransferModerationService::notFound), directory(token), true);
    }

    public Gift gift(String id, String token) {
        return gift(transfers.findBySagaId(id).filter(row -> row.getType() == TransferType.GIFT)
                .orElseThrow(AdminTransferModerationService::notFound), directory(token), true);
    }

    public Results<Issue> issues(Filter filter, int page, int size, String token) {
        validate(filter);
        Directory directory = directory(token);
        List<Issue> rows = issueRows(directory, true).stream()
                .filter(issue -> directory.includes(issue.eventId(), filter))
                .filter(issue -> all(filter.type()) || issue.type().equals(filter.type()))
                .filter(issue -> all(filter.severity()) || issue.severity().equals(filter.severity()))
                .filter(issue -> between(issue.detectedAt(), filter.from(), filter.to()))
                .filter(issue -> !present(filter.q()) || contains(issue.eventTitle(), filter.q())
                        || contains(issue.referenceId(), filter.q()) || contains(issue.eventId(), filter.q()))
                .sorted(Comparator.comparing(Issue::detectedAt, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(Issue::id))
                .toList();
        Map<String, Long> counts = new LinkedHashMap<>();
        counts.put("ALL", (long) rows.size());
        for (String status : List.of(OPEN, IN_PROGRESS, RESOLVED)) {
            counts.put(status, rows.stream().filter(row -> status.equals(row.status())).count());
        }
        if (!all(filter.status())) rows = rows.stream().filter(row -> filter.status().equals(row.status())).toList();
        return new Results<>(slice(rows, page, size), counts, directory.organizers(), directory.eventOptions(filter.organizerId()));
    }

    public Issue issue(String id, String token) {
        Directory directory = directory(token);
        String[] parts = id.split(":", 2);
        if (parts.length != 2) throw notFound();
        return switch (parts[0]) {
            case PRICE_ISSUE -> listings.findById(parts[1]).filter(AdminTransferModerationService::violatesPriceLimit)
                    .map(row -> priceIssue(row, directory, true)).orElseThrow(AdminTransferModerationService::notFound);
            case PAYMENT_ISSUE -> transactions.findById(parts[1]).filter(row -> hasPaymentIssue(row, paymentSaga(row)))
                    .map(row -> paymentIssue(row, directory, true)).orElseThrow(AdminTransferModerationService::notFound);
            case GIFT_ISSUE -> transfers.findBySagaId(parts[1]).filter(row -> row.getType() == TransferType.GIFT)
                    .flatMap(row -> sagas.findById(parts[1])
                            .filter(saga -> GiftTransferFailureService.REJECTED.equals(saga.getLastError()))
                            .map(saga -> giftIssue(row, saga, directory, true))).orElseThrow(AdminTransferModerationService::notFound);
            default -> throw notFound();
        };
    }

    public long issueCount(String token) {
        return issueRows(new Directory(Map.of(), token), false).stream().filter(row -> !RESOLVED.equals(row.status())).count();
    }

    public Overview overview(Filter filter, int page, int size, String token) {
        validate(filter);
        Directory directory = directory(token);
        LocalDate to = filter.to() == null ? LocalDate.now(REPORT_ZONE) : filter.to();
        LocalDate from = filter.from() == null ? to.minusDays(29) : filter.from();
        long days = ChronoUnit.DAYS.between(from, to) + 1;
        if (days < 1 || days > 366) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_REPORT_PERIOD");
        LocalDate previousFrom = from.minusDays(days);
        ReportPeriod current = new ReportPeriod();
        ReportPeriod previous = new ReportPeriod();

        Specification<TicketListing> inScope = (root, query, cb) -> {
            List<Predicate> terms = scope(root, cb, filter, directory);
            if (present(filter.q())) terms.add(directory.searchEvent(root.get("eventId"), filter.q()));
            return cb.and(terms.toArray(Predicate[]::new));
        };
        var periodListings = listings.findAll(inScope.and((root, query, cb) -> dateRange(cb, root.get("createdAt"), from, to)));
        current.listings = periodListings.size();
        for (TicketListing listing : periodListings) {
            if (listing.getEventId() != null) current.byEvent.computeIfAbsent(listing.getEventId(), key -> new EventAmounts());
        }
        previous.listings = listings.count(inScope.and((root, query, cb) ->
                dateRange(cb, root.get("createdAt"), previousFrom, from.minusDays(1))));

        for (MarketplaceTransaction transaction : transactions.findAll((root, query, cb) ->
                cb.and(cb.equal(root.get("status"), MarketplaceTransactionStatus.COMPLETED),
                        dateRange(cb, root.get("completedAt"), previousFrom, to)))) {
            String eventId = transaction.getTicketListing().getEventId();
            if (!matchesEvent(eventId, filter, directory)) continue;
            LocalDate day = transaction.getCompletedAt().atZone(REPORT_ZONE).toLocalDate();
            ReportPeriod period = day.isBefore(from) ? previous : current;
            period.add(eventId, day, Math.max(1, transaction.getTicketIds().size()), 0);
        }
        for (TicketTransfer transfer : transfers.findAll((root, query, cb) ->
                cb.and(cb.equal(root.get("type"), TransferType.GIFT), cb.equal(root.get("status"), TransferStatus.COMPLETED),
                        dateRange(cb, root.get("transferredAt"), previousFrom, to)))) {
            if (!matchesEvent(transfer.getEventId(), filter, directory)) continue;
            LocalDate day = transfer.getTransferredAt().atZone(REPORT_ZONE).toLocalDate();
            ReportPeriod period = day.isBefore(from) ? previous : current;
            period.add(transfer.getEventId(), day, 0, Math.max(1, transfer.getMembers().size()));
        }
        long openIssues = 0;
        for (Issue issue : issueRows(directory, false)) {
            if (!RESOLVED.equals(issue.status()) && matchesEvent(issue.eventId(), filter, directory)) {
                openIssues++;
                if (issue.eventId() != null) current.byEvent.computeIfAbsent(issue.eventId(), key -> new EventAmounts()).issues++;
            }
        }
        Comparator<EventTotals> volume = Comparator.comparingLong(row -> row.resales() + row.gifts());
        if (!"asc".equalsIgnoreCase(filter.direction())) volume = volume.reversed();
        List<EventTotals> eventRows = current.byEvent.entrySet().stream()
                .map(entry -> new EventTotals(entry.getKey(), directory.title(entry.getKey()),
                        directory.organizer(entry.getKey()), entry.getValue().resales, entry.getValue().gifts,
                        entry.getValue().issues))
                .sorted(volume.thenComparing(EventTotals::eventId)).toList();
        List<Point> timeline = current.byDay.isEmpty() ? List.of() : from.datesUntil(to.plusDays(1))
                .map(day -> current.byDay.getOrDefault(day, new Point(day, 0, 0))).toList();
        return new Overview(current.totals(), previous.totals(), openIssues, timeline, slice(eventRows, page, size),
                directory.organizers(), directory.eventOptions(filter.organizerId()));
    }

    private Listing listing(TicketListing row, Directory directory, boolean detail) {
        MarketplaceTransaction transaction = detail ? row.getTransactions().stream()
                .filter(entry -> entry.getStatus() == MarketplaceTransactionStatus.COMPLETED || entry.getPaymentId() != null)
                .max(Comparator.comparing(MarketplaceTransaction::getCreatedAt)).orElse(null) : null;
        List<History> history = new ArrayList<>();
        if (detail) {
            addHistory(history, "CREATED", row.getCreatedAt(), null);
            addHistory(history, "PUBLISHED", row.getPublishedAt(), null);
            if (row.getStatus() != ListingStatus.CANCELLED) addHistory(history, "MODERATED", row.getModeratedAt(), row.getModerationReason());
            else addHistory(history, "CANCELLED", row.getModeratedAt(), row.getModerationReason());
            for (MarketplaceTransaction entry : row.getTransactions()) {
                addHistory(history, "RESERVED", entry.getCreatedAt(), null);
                addHistory(history, "TRANSFER_COMPLETED", entry.getCompletedAt(), null);
                addHistory(history, entry.getStatus().name(), entry.getCancelledAt(), null);
            }
            history.addAll(history(LISTING, row.getId(), directory));
            history.sort(Comparator.comparing(History::at));
        }
        var snapshot = detail && row.getMembers().size() <= 1 ? ticketSnapshot(row.getTicketId()) : null;
        var settlement = transaction == null ? null : settlements.findByMarketplaceTransactionId(transaction.getId()).orElse(null);
        String seat = seatLabel(row.getSectionSnapshot(), row.getRowSnapshot(), row.getSeatSnapshot());
        return new Listing(row.getId(), row.getId(), row.getEventId(), directory.title(row.getEventId()),
                directory.organizer(row.getEventId()), row.getTicketTypeNameSnapshot(), ticketIds(row.getMembers(), row.getTicketId()),
                directory.user(row.getSellerId()), transaction == null ? null : directory.user(transaction.getBuyerId()),
                row.getOriginalPrice(), row.getPrice(), row.getStatus().name(), row.getCreatedAt(), row.getUpdatedAt(), row.getExpiresAt(),
                seat, row.getServiceFeePercent(), settlement == null ? null : settlement.getNetAmount(),
                transaction == null ? null : transaction.getId(), transaction == null ? null : transaction.getStatus().name(),
                row.getPolicyVersion(), row.getMinPriceSnapshot(), row.getMaxPriceSnapshot(), history,
                moderation.canRemove(row), moderation.canPause(row),
                detail ? directory.showtime(row.getEventId(), showtimeId(snapshot, row.getMembers())) : null,
                snapshot == null ? null : snapshot.status(), settlement == null ? null : settlement.getPlatformFee());
    }

    private Gift gift(TicketTransfer row, Directory directory, boolean detail) {
        var saga = row.getStatus() == TransferStatus.COMPLETED && !detail ? null : sagas.findById(row.getSagaId()).orElse(null);
        String status = saga == null ? row.getStatus().name() : switch (Objects.toString(saga.getLastError(), "")) {
            case EXPIRED_REASON -> row.getStatus() == TransferStatus.CANCELLED ? EXPIRED : row.getStatus().name();
            case GiftTransferFailureService.REJECTED -> FAILED;
            default -> row.getStatus().name();
        };
        String recipient = directory.user(row.getToUserId());
        if (!present(recipient)) recipient = maskedEmail(row.getRecipientEmail());
        List<History> history = new ArrayList<>();
        boolean canCancel = saga != null && saga.getState() == SagaState.WAITING_RECIPIENT && isGiftAwaitingRecipient(row);
        var snapshot = detail && row.getMembers().size() <= 1 ? ticketSnapshot(row.getTicketId()) : null;
        Long giftCount = null;
        if (detail) {
            addHistory(history, "CREATED", row.getCreatedAt(), null);
            addHistory(history, "TRANSFER_COMPLETED", row.getTransferredAt(), null);
            if (saga != null) {
                if (row.getStatus() == TransferStatus.CANCELLED) addHistory(history, status, saga.getUpdatedAt(), row.getCancellationReason());
            }
            history.addAll(history(GIFT, row.getSagaId(), directory));
            history.sort(Comparator.comparing(History::at));
            if (row.getMembers().size() <= 1) {
                giftCount = snapshot == null ? transfers.countCompletedGiftsForTicket(row.getTicketId())
                        : (long) snapshot.giftTransferCount();
            }
        }
        return new Gift(row.getSagaId(), row.getSagaId(), row.getEventId(), directory.title(row.getEventId()),
                directory.organizer(row.getEventId()), row.getTicketTypeName(), ticketIds(row.getMembers(), row.getTicketId()),
                directory.user(row.getFromUserId()), recipient, status, row.getCreatedAt(), row.getInvitationExpiresAt(),
                row.getTransferredAt(), row.isRequireEkyc(), row.getRecipientEkycVerified(), row.getMaxGiftCount(),
                giftCount, history, canCancel,
                detail ? directory.showtime(row.getEventId(), showtimeId(snapshot, row.getMembers())) : null,
                snapshot == null ? null : snapshot.status(),
                snapshot == null ? null : Objects.equals(snapshot.ownerId(), row.getToUserId()) ? "RECIPIENT"
                        : Objects.equals(snapshot.ownerId(), row.getFromUserId()) ? "SENDER" : "OTHER_OWNER",
                detail && row.getMembers().size() == 1 ? memberSeat(row.getMembers().getFirst()) : null);
    }

    private List<Issue> issueRows(Directory directory, boolean includeResolved) {
        List<Issue> result = new ArrayList<>();
        for (TicketListing row : listings.findAll((root, query, cb) -> cb.or(
                cb.lessThan(root.<BigDecimal>get("price"), root.<BigDecimal>get("minPriceSnapshot")),
                cb.greaterThan(root.<BigDecimal>get("price"), root.<BigDecimal>get("maxPriceSnapshot"))))) {
            Issue issue = priceIssue(row, directory, false);
            if (includeResolved || !RESOLVED.equals(issue.status())) result.add(issue);
        }
        for (MarketplaceTransaction row : transactions.findByStatus(MarketplaceTransactionStatus.REFUND_PENDING)) {
            result.add(paymentIssue(row, directory, false));
        }
        for (MarketplaceTransaction row : transactions.findAdminDelayedTransfers(Instant.now(), includeResolved)) {
            result.add(paymentIssue(row, directory, false));
        }
        for (MarketplaceSaga saga : sagas.findByTypeAndLastError("GIFT_TRANSFER", GiftTransferFailureService.REJECTED)) {
            transfers.findBySagaId(saga.getId()).ifPresent(gift -> {
                Issue issue = giftIssue(gift, saga, directory, false);
                if (includeResolved || !RESOLVED.equals(issue.status())) result.add(issue);
            });
        }
        if (includeResolved) {
            for (MarketplaceTransaction row : transactions.findByStatus(MarketplaceTransactionStatus.REFUNDED)) {
                result.add(paymentIssue(row, directory, false));
            }
        }
        return result;
    }

    private Issue priceIssue(TicketListing row, Directory directory, boolean detail) {
        String id = PRICE_ISSUE + ":" + row.getId();
        String status = reviewStatus(id);
        if (!RESOLVED.equals(status) && (row.getStatus() == ListingStatus.CANCELLED || row.getStatus() == ListingStatus.EXPIRED)) {
            status = RESOLVED;
        }
        var ticket = detail && row.getMembers().size() <= 1 ? ticketSnapshot(row.getTicketId()) : null;
        return new Issue(id, PRICE_ISSUE, "Giá bán lại vượt giới hạn",
                "Giá đăng bán nằm ngoài khoảng giá được lưu khi tạo tin.", row.getId(), LISTING, row.getEventId(),
                directory.title(row.getEventId()), directory.organizer(row.getEventId()), row.getCreatedAt(),
                "HIGH", status, detail ? history(ISSUE, id, directory) : List.of(), null,
                !RESOLVED.equals(status) && row.getStatus() != ListingStatus.ACTIVE, !RESOLVED.equals(status),
                null, null, null, ticket == null ? null : ticket.status());
    }

    private Issue giftIssue(TicketTransfer gift, MarketplaceSaga saga, Directory directory, boolean detail) {
        String id = GIFT_ISSUE + ":" + gift.getSagaId();
        String status = reviewStatus(id);
        var ticket = detail && gift.getMembers().size() <= 1 ? ticketSnapshot(gift.getTicketId()) : null;
        return new Issue(id, GIFT_ISSUE, "Chuyển quyền sở hữu vé tặng thất bại",
                "Dịch vụ vé đã từ chối chuyển quyền sở hữu. Kiểm tra kết quả nhả vé trước khi đánh dấu đã xử lý.",
                gift.getSagaId(), GIFT, gift.getEventId(), directory.title(gift.getEventId()),
                directory.organizer(gift.getEventId()), saga.getUpdatedAt(), "HIGH", status,
                detail ? history(ISSUE, id, directory) : List.of(), null,
                !RESOLVED.equals(status) && saga.getState() == SagaState.COMPENSATED, !RESOLVED.equals(status),
                null, null, FAILED, ticket == null ? null : ticket.status());
    }

    private Issue paymentIssue(MarketplaceTransaction row, Directory directory, boolean detail) {
        TicketListing listing = row.getTicketListing();
        String id = PAYMENT_ISSUE + ":" + row.getId();
        var evidence = paymentEvidence(directory.token, row);
        String paymentStatus = evidence == null ? null : evidence.status();
        String status = paymentCompleted(row) || "REFUNDED".equals(paymentStatus)
                ? RESOLVED : reviewStatus(id);
        String url = evidence == null ? null : "/admin/reconciliation?transferIssue="
                + java.net.URLEncoder.encode(id, java.nio.charset.StandardCharsets.UTF_8);
        String description = row.getStatus() == MarketplaceTransactionStatus.TRANSFERRING
                || row.getStatus() == MarketplaceTransactionStatus.COMPLETED
                ? "Giao dịch chuyển quyền sở hữu phải thử lại và đã vượt thời hạn xử lý."
                : "Chuyển quyền sở hữu không thành công. Trạng thái xử lý lấy từ giao dịch thanh toán.";
        var ticket = detail && row.getTicketIds().size() <= 1
                ? ticketSnapshot(row.getTicketIds().stream().findFirst().orElse(listing.getTicketId())) : null;
        return new Issue(id, PAYMENT_ISSUE, "Chuyển quyền sở hữu vé bán lại chậm hoặc thất bại", description,
                row.getId(), "TRANSACTION", listing.getEventId(), directory.title(listing.getEventId()),
                directory.organizer(listing.getEventId()), row.getUpdatedAt(), "CRITICAL", status,
                detail ? history(ISSUE, id, directory) : List.of(), url, false, !RESOLVED.equals(status),
                evidence == null ? null : row.getPaymentId(), paymentStatus, row.getStatus().name(),
                ticket == null ? null : ticket.status());
    }

    private MarketplaceSaga paymentSaga(MarketplaceTransaction row) {
        return row.getSagaId() == null ? null : sagas.findById(row.getSagaId()).orElse(null);
    }

    private AdminTransferPaymentClient.Evidence paymentEvidence(String token, MarketplaceTransaction row) {
        if (!present(row.getPaymentId())) return null;
        try {
            var evidence = payments.evidence(token, row.getPaymentId());
            return evidence != null && row.getId().equals(evidence.bookingId()) ? evidence : null;
        } catch (FeignException.NotFound ignored) {
            return null;
        }
    }

    private String reviewStatus(String id) {
        return audit.findFirstByTargetTypeAndTargetIdOrderByRecordedAtDesc(ISSUE, id)
                .map(AdminTransferAudit::getAction).orElse(OPEN);
    }

    private List<History> history(String kind, String id, Directory directory) {
        return audit.findByTargetTypeAndTargetIdOrderByRecordedAtAsc(kind, id).stream()
                .map(row -> new History(row.getAction(), row.getRecordedAt(), row.getReason(), directory.user(row.getActorId())))
                .toList();
    }

    private Directory directory(String token) {
        List<Event> entries = events.events(token, "ALL");
        Map<String, Event> indexed = new LinkedHashMap<>();
        for (Event entry : entries) indexed.put(entry.id(), entry);
        return new Directory(indexed, token);
    }

    private Set<String> subjects(String token, String query) {
        if (!present(query)) return Set.of();
        Set<String> subjects = new LinkedHashSet<>();
        int page = 1;
        AdminTransferUserClient.Users result;
        do {
            result = users.users(token, query.strip(), page++, 100);
            subjects.addAll(result.content());
        } while (!result.last() && !result.content().isEmpty());
        return subjects;
    }

    private class Directory {
        private final Map<String, Event> entries;
        private final String token;
        private final Map<String, Optional<String>> names = new HashMap<>();

        private Directory(Map<String, Event> entries, String token) {
            this.entries = entries;
            this.token = token;
        }

        private String title(String id) {
            return id == null || !entries.containsKey(id) ? null : entries.get(id).title();
        }

        private String organizer(String id) {
            return id == null || !entries.containsKey(id) ? null : entries.get(id).organizerName();
        }

        private String showtime(String id, String showtimeId) {
            var event = id == null ? null : entries.get(id);
            if (event == null || event.showtimes() == null || showtimeId == null) return null;
            return event.showtimes().stream().filter(row -> showtimeId.equals(row.id())).findFirst()
                    .map(AdminTransferDirectoryClient.Showtime::name).orElse(null);
        }

        private String user(String id) {
            if (!present(id)) return null;
            return names.computeIfAbsent(id, value -> {
                try {
                    return Optional.ofNullable(users.user(token, value)).map(UserServiceClient.PublicUser::fullName);
                } catch (FeignException.NotFound ignored) {
                    return Optional.empty();
                }
            }).orElse(null);
        }

        private List<Option> organizers() {
            Map<String, String> organizers = new LinkedHashMap<>();
            entries.values().stream().filter(entry -> present(entry.primaryOrganizerId()) && present(entry.organizerName()))
                    .forEach(entry -> organizers.putIfAbsent(entry.primaryOrganizerId(), entry.organizerName()));
            return organizers.entrySet().stream().map(entry -> new Option(entry.getKey(), entry.getValue()))
                    .sorted(Comparator.comparing(Option::name)).toList();
        }

        private List<Option> eventOptions(String organizer) {
            return entries.values().stream().filter(entry -> all(organizer) || organizer.equals(entry.primaryOrganizerId()))
                    .filter(entry -> present(entry.title())).map(entry -> new Option(entry.id(), entry.title()))
                    .sorted(Comparator.comparing(Option::name)).toList();
        }

        private List<String> eventIds(String organizer) {
            return entries.values().stream().filter(entry -> organizer.equals(entry.primaryOrganizerId())).map(Event::id).toList();
        }

        private Predicate searchEvent(Path<String> eventId, String keyword) {
            return eventId.in(entries.values().stream().filter(entry -> contains(entry.title(), keyword)
                    || contains(entry.id(), keyword)).map(Event::id).toList());
        }

        private boolean includes(String id, Filter filter) {
            return (all(filter.eventId()) || filter.eventId().equals(id))
                    && (all(filter.organizerId()) || (id != null && entries.containsKey(id)
                    && filter.organizerId().equals(entries.get(id).primaryOrganizerId())));
        }
    }

    private static boolean matchesEvent(String id, Filter filter, Directory directory) {
        return directory.includes(id, filter)
                && (!present(filter.q()) || contains(id, filter.q()) || contains(directory.title(id), filter.q()));
    }

    private static List<Predicate> scope(Path<?> root, CriteriaBuilder cb, Filter filter, Directory directory) {
        List<Predicate> terms = new ArrayList<>();
        if (!all(filter.eventId())) terms.add(cb.equal(root.get("eventId"), filter.eventId()));
        if (!all(filter.organizerId())) terms.add(root.get("eventId").in(directory.eventIds(filter.organizerId())));
        return terms;
    }

    private static Specification<TicketListing> listingStatus(ListingStatus status) {
        return (root, query, cb) -> cb.equal(root.get("status"), status);
    }

    private static Specification<TicketTransfer> giftStatus(String status) {
        if (FAILED.equals(status)) return (root, query, cb) -> giftEndReason(root, query, cb, GiftTransferFailureService.REJECTED);
        if (EXPIRED.equals(status)) {
            return (root, query, cb) -> cb.and(cb.equal(root.get("status"), TransferStatus.CANCELLED),
                    giftEndReason(root, query, cb, EXPIRED_REASON));
        }
        TransferStatus filter = enumValue(TransferStatus.class, status);
        return (root, query, cb) -> {
            Predicate state = cb.equal(root.get("status"), filter);
            if (filter == TransferStatus.COMPLETED) return state;
            Predicate noFailure = cb.not(giftEndReason(root, query, cb, GiftTransferFailureService.REJECTED));
            return filter == TransferStatus.CANCELLED ? cb.and(state, noFailure, cb.not(giftEndReason(root, query, cb, EXPIRED_REASON)))
                    : cb.and(state, noFailure);
        };
    }

    private static Predicate giftEndReason(Path<TicketTransfer> transfer, jakarta.persistence.criteria.CriteriaQuery<?> query,
                                            CriteriaBuilder cb, String error) {
        var subquery = query.subquery(Integer.class);
        var saga = subquery.from(MarketplaceSaga.class);
        subquery.select(cb.literal(1)).where(cb.equal(saga.get("id"), transfer.get("sagaId")),
                cb.equal(saga.get("lastError"), error));
        return cb.exists(subquery);
    }

    private static <T> Predicate matchingMember(jakarta.persistence.criteria.Root<T> root,
                                                 jakarta.persistence.criteria.CriteriaQuery<?> query,
                                                 CriteriaBuilder cb, String q) {
        var match = query.subquery(Integer.class);
        var member = match.correlate(root).join("members");
        match.select(cb.literal(1)).where(like(cb, member.get("ticketId"), q));
        return cb.exists(match);
    }

    private static Predicate like(CriteriaBuilder cb, Path<String> field, String q) {
        String escaped = q.strip().toLowerCase(Locale.ROOT).replace("!", "!!").replace("%", "!%").replace("_", "!_");
        return cb.like(cb.lower(field), "%" + escaped + "%", '!');
    }

    private static Predicate dateRange(CriteriaBuilder cb, Path<Instant> date, LocalDate from, LocalDate to) {
        List<Predicate> conditions = new ArrayList<>();
        addDateRange(conditions, cb, date, from, to);
        return cb.and(conditions.toArray(Predicate[]::new));
    }

    private static void addDateRange(List<Predicate> terms, CriteriaBuilder cb, Path<Instant> date, LocalDate from, LocalDate to) {
        if (from != null) terms.add(cb.greaterThanOrEqualTo(date, from.atStartOfDay(REPORT_ZONE).toInstant()));
        if (to != null) terms.add(cb.lessThan(date, to.plusDays(1).atStartOfDay(REPORT_ZONE).toInstant()));
    }

    private static boolean between(Instant instant, LocalDate from, LocalDate to) {
        if (from == null && to == null) return true;
        if (instant == null) return false;
        LocalDate date = instant.atZone(REPORT_ZONE).toLocalDate();
        return (from == null || !date.isBefore(from)) && (to == null || !date.isAfter(to));
    }

    private static void validate(Filter filter) {
        if (filter.from() != null && filter.to() != null && filter.from().isAfter(filter.to())
                || filter.minPrice() != null && filter.minPrice().signum() < 0
                || filter.maxPrice() != null && filter.maxPrice().signum() < 0
                || filter.minPrice() != null && filter.maxPrice() != null && filter.minPrice().compareTo(filter.maxPrice()) > 0
                || filter.q() != null && filter.q().length() > 160) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_TRANSFER_FILTER");
        }
    }

    private static <T extends Enum<T>> T enumValue(Class<T> type, String value) {
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException ignored) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_TRANSFER_STATUS");
        }
    }

    private static boolean all(String value) {
        return !present(value) || "ALL".equalsIgnoreCase(value);
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    private static boolean contains(String value, String keyword) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(keyword.strip().toLowerCase(Locale.ROOT));
    }

    private static List<String> ticketIds(List<TicketMemberSnapshot> members, String ticketId) {
        return members.isEmpty() ? List.of(ticketId) : members.stream().map(TicketMemberSnapshot::getTicketId).toList();
    }

    private static void addHistory(List<History> list, String action, Instant at, String reason) {
        if (at != null) list.add(new History(action, at, reason, null));
    }

    private static String maskedEmail(String email) {
        return present(email) && email.indexOf('@') > 0 ? email.charAt(0) + "***" + email.substring(email.indexOf('@')) : null;
    }

    private AdminTransferTicketClient.Snapshot ticketSnapshot(String id) {
        if (!present(ticketServiceToken) || !present(id)) return null;
        try {
            return ticketDirectory.snapshot(ticketServiceToken, id);
        } catch (FeignException.NotFound ignored) {
            return null;
        }
    }

    private static String showtimeId(AdminTransferTicketClient.Snapshot snapshot, List<TicketMemberSnapshot> members) {
        if (snapshot != null && present(snapshot.showtimeId())) return snapshot.showtimeId();
        if (members.isEmpty()) return null;
        String id = members.getFirst().getShowtimeId();
        return members.stream().allMatch(row -> Objects.equals(row.getShowtimeId(), id)) ? id : null;
    }

    private static String memberSeat(TicketMemberSnapshot seat) {
        return seatLabel(seat.getSection(), seat.getRow(), seat.getSeat());
    }

    private static String seatLabel(String... parts) {
        String label = Arrays.stream(parts).filter(AdminTransferQueryService::present).collect(Collectors.joining(" · "));
        return label.isEmpty() ? null : label;
    }

    private static PageRequest pageable(int page, int size) {
        return PageRequest.of(Math.max(0, page), Math.clamp(size, 1, 100), NEWEST);
    }

    private static <T> Page<T> copyPage(org.springframework.data.domain.Page<T> page) {
        return new Page<>(page.getContent(), page.getTotalElements(), page.getTotalPages(), page.getNumber(), page.getSize());
    }

    private static <T> Page<T> slice(List<T> rows, int page, int size) {
        PageRequest request = pageable(page, size);
        int start = (int) Math.min(request.getOffset(), rows.size());
        int end = Math.min(start + request.getPageSize(), rows.size());
        return copyPage(new org.springframework.data.domain.PageImpl<>(rows.subList(start, end), request, rows.size()));
    }

    private static class EventAmounts {
        private long resales;
        private long gifts;
        private long issues;
    }

    private static class ReportPeriod {
        private long listings;
        private long resales;
        private long gifts;
        private final Map<String, EventAmounts> byEvent = new HashMap<>();
        private final Map<LocalDate, Point> byDay = new HashMap<>();

        private void add(String eventId, LocalDate date, long resaleVolume, long giftVolume) {
            resales += resaleVolume;
            gifts += giftVolume;
            byDay.merge(date, new Point(date, resaleVolume, giftVolume),
                    (a, b) -> new Point(date, a.resales() + b.resales(), a.gifts() + b.gifts()));
            if (eventId == null) return;
            EventAmounts event = byEvent.computeIfAbsent(eventId, key -> new EventAmounts());
            event.resales += resaleVolume;
            event.gifts += giftVolume;
        }

        private Totals totals() {
            return new Totals(listings, resales, gifts);
        }
    }
}
