package com.haloticket.marketplace_service.dto;

import org.springframework.format.annotation.DateTimeFormat;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

public final class AdminTransferDtos {
    private AdminTransferDtos() {}

    public record Filter(String q, String organizerId, String eventId, String status, String type, String severity,
                         String ticketType, BigDecimal minPrice, BigDecimal maxPrice,
                         @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                         @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                         String sort, String direction, Boolean recipientVerified) {}
    public record Option(String id, String name) {}
    public record Page<T>(List<T> content, long totalElements, int totalPages, int number, int size) {}
    public record Results<T>(Page<T> page, Map<String, Long> counts, List<Option> organizers, List<Option> eventOptions) {}
    public record Totals(long listings, long resales, long gifts) {}
    public record Point(LocalDate date, long resales, long gifts) {}
    public record EventTotals(String eventId, String title, String organizerName, long resales, long gifts, long openIssues) {}
    public record Overview(Totals current, Totals previous, long openIssues, List<Point> timeline, Page<EventTotals> events,
                           List<Option> organizers, List<Option> eventOptions) {}
    public record History(String action, Instant at, String reason, String actor) {}
    public record Listing(String id, String code, String eventId, String eventTitle, String organizerName, String ticketType,
                          List<String> ticketIds, String seller, String buyer, BigDecimal originalPrice, BigDecimal price,
                          String status, Instant createdAt, Instant updatedAt, Instant expiresAt, String seat,
                          BigDecimal feePercent, BigDecimal netAmount, String transactionId, String paymentStatus,
                          Long policyVersion, BigDecimal minPrice, BigDecimal maxPrice, List<History> history,
                          boolean canRemove, boolean canPause, String showtime, String ticketStatus, BigDecimal serviceFee) {}
    public record Gift(String id, String code, String eventId, String eventTitle, String organizerName, String ticketType,
                       List<String> ticketIds, String sender, String recipient, String status, Instant createdAt,
                       Instant expiresAt, Instant completedAt, boolean requiresEkyc, Boolean recipientVerified, int maxGiftCount,
                       Long giftCount, List<History> history, boolean canCancel, String showtime, String ticketStatus,
                       String ownershipStatus, String seat) {}
    public record Issue(String id, String type, String title, String description, String referenceId, String referenceType,
                        String eventId, String eventTitle, String organizerName, Instant detectedAt, String severity,
                        String status, List<History> history, String actionUrl, boolean canResolve, boolean canReview,
                        String paymentId, String paymentStatus, String transferStatus, String ticketStatus) {}
    public record IssueCount(long openCount) {}
    public record PolicyDraft(Long expectedVersion, Boolean resaleEnabled, BigDecimal minResalePercent,
                              BigDecimal maxResalePercent, BigDecimal maxServiceFeePercent,
                              Boolean giftEnabled, Boolean requireGiftEkyc, Integer maxGiftCount) {}
    public record PolicyImpact(int affectedEvents, long activeListings, long reservedListings, long pendingGifts,
                               long paymentInProgress) {}
    public record Action(String reason, String status) {}
}
