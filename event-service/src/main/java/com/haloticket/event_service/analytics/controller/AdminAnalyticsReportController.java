package com.haloticket.event_service.analytics.controller;

import com.haloticket.event_service.analytics.dto.AdminAnalyticsReportDtos.*;
import com.haloticket.event_service.analytics.service.AdminAnalyticsReportService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.Map;

/** API 6 tab cho module Báo cáo & thống kê quản trị (bảo vệ bằng {@code ROLE_ADMIN}). */
@RestController
@RequestMapping("/api/events/admin/reports")
@RequiredArgsConstructor
public class AdminAnalyticsReportController {

    private final AdminAnalyticsReportService service;

    @GetMapping("/overview")
    public ResponseEntity<OverviewReportResponse> overview(
            @RequestHeader("Authorization") String authorization,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String categoryId,
            @RequestParam(required = false) String organizerId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String location,
            @RequestParam(required = false) String eventId,
            @RequestParam(defaultValue = "revenue") String sort,
            @RequestParam(defaultValue = "desc") String dir,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int size) {
        return ResponseEntity.ok(service.overview(authorization, from, to, q, categoryId, organizerId,
                status, location, eventId, sort, dir, page, size, false));
    }

    @GetMapping("/overview/export")
    public ResponseEntity<OverviewReportResponse> exportOverview(
            @RequestHeader("Authorization") String authorization,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String categoryId,
            @RequestParam(required = false) String organizerId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String location,
            @RequestParam(required = false) String eventId,
            @RequestParam(defaultValue = "revenue") String sort,
            @RequestParam(defaultValue = "desc") String dir) {
        return ResponseEntity.ok(service.overview(authorization, from, to, q, categoryId, organizerId,
                status, location, eventId, sort, dir, 1, 10, true));
    }

    @GetMapping("/revenue")
    public ResponseEntity<RevenueReportResponse> revenue(
            @RequestHeader("Authorization") String authorization,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String categoryId,
            @RequestParam(required = false) String organizerId,
            @RequestParam(required = false) String paymentMethod,
            @RequestParam(required = false) String eventId,
            @RequestParam(defaultValue = "grossRevenue") String sort,
            @RequestParam(defaultValue = "desc") String dir,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int size) {
        return ResponseEntity.ok(service.revenue(authorization, from, to, q, categoryId, organizerId,
                paymentMethod, eventId, sort, dir, page, size, false));
    }

    @GetMapping("/revenue/export")
    public ResponseEntity<RevenueReportResponse> exportRevenue(
            @RequestHeader("Authorization") String authorization,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String categoryId,
            @RequestParam(required = false) String organizerId,
            @RequestParam(required = false) String paymentMethod,
            @RequestParam(required = false) String eventId,
            @RequestParam(defaultValue = "grossRevenue") String sort,
            @RequestParam(defaultValue = "desc") String dir) {
        return ResponseEntity.ok(service.revenue(authorization, from, to, q, categoryId, organizerId,
                paymentMethod, eventId, sort, dir, 1, 10, true));
    }

    @GetMapping("/tickets")
    public ResponseEntity<TicketsReportResponse> tickets(
            @RequestHeader("Authorization") String authorization,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String categoryId,
            @RequestParam(required = false) String organizerId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String eventId,
            @RequestParam(required = false) String ticketTypeId,
            @RequestParam(defaultValue = "soldQuantity") String sort,
            @RequestParam(defaultValue = "desc") String dir,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int size) {
        return ResponseEntity.ok(service.tickets(authorization, from, to, q, categoryId, organizerId,
                status, eventId, ticketTypeId, sort, dir, page, size, false));
    }

    @GetMapping("/tickets/export")
    public ResponseEntity<TicketsReportResponse> exportTickets(
            @RequestHeader("Authorization") String authorization,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String categoryId,
            @RequestParam(required = false) String organizerId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String eventId,
            @RequestParam(required = false) String ticketTypeId,
            @RequestParam(defaultValue = "soldQuantity") String sort,
            @RequestParam(defaultValue = "desc") String dir) {
        return ResponseEntity.ok(service.tickets(authorization, from, to, q, categoryId, organizerId,
                status, eventId, ticketTypeId, sort, dir, 1, 10, true));
    }

    @GetMapping("/orders")
    public ResponseEntity<OrdersReportResponse> orders(
            @RequestHeader("Authorization") String authorization,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String organizerId,
            @RequestParam(required = false) String eventId,
            @RequestParam(required = false) String paymentMethod,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Double minAmount,
            @RequestParam(required = false) Double maxAmount,
            @RequestParam(defaultValue = "createdAt") String sort,
            @RequestParam(defaultValue = "desc") String dir,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int size) {
        return ResponseEntity.ok(service.orders(authorization, from, to, q, organizerId, eventId,
                paymentMethod, status, minAmount, maxAmount, sort, dir, page, size, false));
    }

    @GetMapping("/orders/export")
    public ResponseEntity<OrdersReportResponse> exportOrders(
            @RequestHeader("Authorization") String authorization,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String organizerId,
            @RequestParam(required = false) String eventId,
            @RequestParam(required = false) String paymentMethod,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Double minAmount,
            @RequestParam(required = false) Double maxAmount,
            @RequestParam(defaultValue = "createdAt") String sort,
            @RequestParam(defaultValue = "desc") String dir) {
        return ResponseEntity.ok(service.orders(authorization, from, to, q, organizerId, eventId,
                paymentMethod, status, minAmount, maxAmount, sort, dir, 1, 10, true));
    }

    @GetMapping("/events")
    public ResponseEntity<EventsReportResponse> events(
            @RequestHeader("Authorization") String authorization,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String categoryId,
            @RequestParam(required = false) String organizerId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String location,
            @RequestParam(defaultValue = "revenue") String sort,
            @RequestParam(defaultValue = "desc") String dir,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int size) {
        return ResponseEntity.ok(service.events(authorization, from, to, q, categoryId, organizerId,
                status, location, sort, dir, page, size, false));
    }

    @GetMapping("/events/export")
    public ResponseEntity<EventsReportResponse> exportEvents(
            @RequestHeader("Authorization") String authorization,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String categoryId,
            @RequestParam(required = false) String organizerId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String location,
            @RequestParam(defaultValue = "revenue") String sort,
            @RequestParam(defaultValue = "desc") String dir) {
        return ResponseEntity.ok(service.events(authorization, from, to, q, categoryId, organizerId,
                status, location, sort, dir, 1, 10, true));
    }

    @GetMapping("/checkin")
    public ResponseEntity<CheckinReportResponse> checkin(
            @RequestHeader("Authorization") String authorization,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String organizerId,
            @RequestParam(required = false) String eventId,
            @RequestParam(required = false) String showtimeId,
            @RequestParam(required = false) String gate,
            @RequestParam(defaultValue = "false") boolean includeUpcoming,
            @RequestParam(defaultValue = "checkinRate") String sort,
            @RequestParam(defaultValue = "desc") String dir,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int size) {
        return ResponseEntity.ok(service.checkin(authorization, from, to, q, organizerId, eventId,
                showtimeId, gate, includeUpcoming, sort, dir, page, size, false));
    }

    @GetMapping("/checkin/export")
    public ResponseEntity<CheckinReportResponse> exportCheckin(
            @RequestHeader("Authorization") String authorization,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String organizerId,
            @RequestParam(required = false) String eventId,
            @RequestParam(required = false) String showtimeId,
            @RequestParam(required = false) String gate,
            @RequestParam(defaultValue = "false") boolean includeUpcoming,
            @RequestParam(defaultValue = "checkinRate") String sort,
            @RequestParam(defaultValue = "desc") String dir) {
        return ResponseEntity.ok(service.checkin(authorization, from, to, q, organizerId, eventId,
                showtimeId, gate, includeUpcoming, sort, dir, 1, 10, true));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> reportError(ResponseStatusException exception) {
        return ResponseEntity.status(exception.getStatusCode())
                .body(Map.of("message", exception.getReason() == null ? "Yêu cầu báo cáo không hợp lệ." : exception.getReason()));
    }
}
