package com.haloticket.marketplace_service.dto;

import java.math.BigDecimal;
import java.time.Instant;

/** Tóm tắt một sự kiện có vé bán lại: số tin đang mở và giá thấp nhất. */
public record ResaleEventSummary(String eventId, long activeListings, BigDecimal minPrice, long availableTickets,
                                 Instant firstPublishedAt, Instant lastPublishedAt) {}
