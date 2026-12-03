package com.haloticket.ticket_service.controller;

import com.haloticket.ticket_service.repository.TicketRepository;
import com.haloticket.ticket_service.repository.TicketTypeRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Đối soát chỉ đọc (và một thao tác sửa tồn kho) cho booking-service. Chỉ dùng giữa các dịch vụ: gateway vẫn có thể định tuyến tới đây
 * nên mọi lời gọi phải mang token dùng chung; chưa cấu hình token thì từ chối tất cả.
 */
@RestController
@RequestMapping("/api/internal/tickets")
public class InternalReconciliationController {

    static final String TOKEN_HEADER = "X-Internal-Token";
    static final int MAX_BOOKING_IDS = 500;
    static final int MAX_LIMIT = 500;
    static final int DEFAULT_LIMIT = 200;

    private final TicketRepository tickets;
    private final TicketTypeRepository ticketTypes;
    private final String serviceToken;

    /** Khởi tạo với các repository vé, loại vé và token dịch vụ ({@code ticket.stock-reservation.internal-token}). */
    public InternalReconciliationController(TicketRepository tickets, TicketTypeRepository ticketTypes,
            @Value("${ticket.stock-reservation.internal-token:}") String serviceToken) {
        this.tickets = tickets;
        this.ticketTypes = ticketTypes;
        this.serviceToken = serviceToken;
    }

    /** Yêu cầu đếm vé đã phát hành theo danh sách mã booking. */
    public record IssuedCountsRequest(List<String> bookingIds) {}

    /** Mỗi mã được yêu cầu đều có trong kết quả; booking không có vé thì đếm 0. Tối đa 500 mã mỗi lần. */
    @PostMapping("/issued-counts")
    @Transactional(readOnly = true)
    public Map<String, Object> issuedCounts(@RequestBody IssuedCountsRequest request,
            @RequestHeader(value = TOKEN_HEADER, required = false) String token) {
        requireToken(token);
        List<String> raw = request == null || request.bookingIds() == null ? List.of() : request.bookingIds();
        if (raw.size() > MAX_BOOKING_IDS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "TOO_MANY_BOOKING_IDS");
        }
        Set<String> ids = new LinkedHashSet<>();
        for (String id : raw) {
            if (id != null && !id.isBlank()) ids.add(id);
        }
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String id : ids) counts.put(id, 0L);
        if (!ids.isEmpty()) {
            for (Object[] row : tickets.countIssuedByBookingIds(ids)) {
                counts.put((String) row[0], ((Number) row[1]).longValue());
            }
        }
        return Map.of("counts", counts);
    }

    /** Chỉ liệt kê loại vé có chênh lệch hoặc ghi chú, sắp theo sự kiện rồi tên; {@code limit} mặc định 200, tối đa 500. */
    @GetMapping("/stock-reconciliation")
    @Transactional(readOnly = true)
    public List<Map<String, Object>> stockReconciliation(@RequestParam(value = "limit", required = false) Integer limit,
            @RequestHeader(value = TOKEN_HEADER, required = false) String token) {
        requireToken(token);
        int effective = limit == null ? DEFAULT_LIMIT : Math.min(MAX_LIMIT, Math.max(1, limit));
        return ticketTypes.findStockDiscrepancies(effective).stream().map(InternalReconciliationController::stockRow).toList();
    }

    @GetMapping("/stock-reconciliation/{ticketTypeId}")
    @Transactional(readOnly = true)
    public Map<String, Object> stockState(@PathVariable String ticketTypeId,
            @RequestHeader(value = TOKEN_HEADER, required = false) String token) {
        requireToken(token);
        return ticketTypes.findStockState(ticketTypeId).stream().findFirst().map(InternalReconciliationController::stockRow)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "TICKET_TYPE_NOT_FOUND"));
    }

    private static Map<String, Object> stockRow(Object[] r) {
        Integer initial = intOrNull(r[4]);
        Integer remaining = intOrNull(r[5]);
        int held = intOrNull(r[6]) == null ? 0 : intOrNull(r[6]);
        long issued = r[7] == null ? 0 : ((Number) r[7]).longValue();
        long heldByReservations = r[8] == null ? 0 : ((Number) r[8]).longValue();
        long expiredHeld = r.length > 9 && r[9] != null ? ((Number) r[9]).longValue() : 0;

        List<String> notes = new ArrayList<>();
        if (initial == null) notes.add("INITIAL_QUANTITY_NULL");
        if (remaining != null && remaining < 0) notes.add("REMAINING_NEGATIVE");
        if (remaining != null && held > remaining) notes.add("HELD_EXCEEDS_REMAINING");
        if (initial != null && remaining != null && remaining > initial) notes.add("REMAINING_EXCEEDS_INITIAL");

        Map<String, Object> row = new LinkedHashMap<>();
        row.put("ticketTypeId", r[0]);
        row.put("eventId", r[1]);
        row.put("showtimeId", r[2]);
        row.put("name", r[3]);
        row.put("initial", initial);
        row.put("remaining", remaining);
        row.put("held", held);
        row.put("issued", issued);
        row.put("heldByReservations", heldByReservations);
        row.put("activeHeld", heldByReservations - expiredHeld);
        row.put("expiredHeld", expiredHeld);
        row.put("diffStockVsIssued", initial == null || remaining == null ? null : Math.max(0, initial - remaining) - issued);
        row.put("diffHeldVsReservations", held - heldByReservations);
        row.put("note", notes.isEmpty() ? null : String.join("; ", notes));
        return row;
    }

    /**
     * Sửa một loại vé: số còn lại := số ban đầu - số đã phát hành (dòng chưa có số ban đầu thì số ban đầu := số còn lại + đã phát hành).
     * Từ chối, không đổi gì, khi kết quả âm hoặc thấp hơn số đang được các booking chưa thanh toán giữ chỗ.
     */
    @PostMapping("/stock-reconciliation/{ticketTypeId}/fix")
    @Transactional
    public Map<String, Object> fixStock(@PathVariable String ticketTypeId,
            @RequestHeader(value = TOKEN_HEADER, required = false) String token) {
        requireToken(token);
        return fixStock(ticketTypeId, null, null, null, null);
    }

    @PostMapping("/stock-reconciliation/{ticketTypeId}/fix-confirmed")
    @Transactional
    public Map<String, Object> fixConfirmedStock(@PathVariable String ticketTypeId,
            @RequestHeader(value = TOKEN_HEADER, required = false) String token,
            @RequestParam int initial, @RequestParam int remaining, @RequestParam int held, @RequestParam long issued) {
        requireToken(token);
        if (initial < 0 || held < 0 || issued < 0) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_STOCK_PREVIEW");
        }
        return fixStock(ticketTypeId, initial, remaining, held, issued);
    }

    private Map<String, Object> fixStock(String ticketTypeId, Integer initial, Integer remaining, Integer held, Long issued) {
        var type = ticketTypes.findById(ticketTypeId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "TICKET_TYPE_NOT_FOUND"));
        long currentIssued = tickets.countPrimaryIssuedByTicketType(ticketTypeId);
        if (initial != null) {
            long target = initial - issued;
            if (currentIssued != issued || target == remaining || target < held
                    || ticketTypes.setConfirmedStock(ticketTypeId, initial, remaining, held, issued, (int) target) == 0) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "STOCK_PREVIEW_CHANGED");
            }
        } else if (type.getInitialQuantity() == null) {
            if (type.getTotalQuantity() == null) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "INITIAL_QUANTITY_UNKNOWN");
            ticketTypes.backfillInitialQuantityAtomic(ticketTypeId);
        } else {
            long target = type.getInitialQuantity() - currentIssued;
            if (target < 0) throw new ResponseStatusException(HttpStatus.CONFLICT, "INITIAL_BELOW_ISSUED");
            if (ticketTypes.setTotalQuantityAtomic(ticketTypeId, (int) target) == 0) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "REMAINING_BELOW_HELD");
            }
        }
        var fresh = ticketTypes.findById(ticketTypeId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "TICKET_TYPE_NOT_FOUND"));
        Integer freshInitial = fresh.getInitialQuantity();
        Integer freshRemaining = fresh.getTotalQuantity();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("ticketTypeId", fresh.getId());
        row.put("eventId", fresh.getEventId());
        row.put("showtimeId", fresh.getShowtimeId());
        row.put("name", fresh.getName());
        row.put("initial", freshInitial);
        row.put("remaining", freshRemaining);
        row.put("held", fresh.getReservedQuantity() == null ? 0 : fresh.getReservedQuantity());
        row.put("issued", currentIssued);
        row.put("heldByReservations", null);
        row.put("diffStockVsIssued", freshInitial == null || freshRemaining == null ? null : Math.max(0, freshInitial - freshRemaining) - currentIssued);
        row.put("diffHeldVsReservations", null);
        row.put("note", null);
        return row;
    }

    /** Đổi giá trị số từ truy vấn native sang {@code Integer}, giữ {@code null}. */
    private static Integer intOrNull(Object value) {
        return value == null ? null : ((Number) value).intValue();
    }

    /** Kiểm tra token dịch vụ bằng so sánh thời gian không đổi; sai, thiếu hoặc chưa cấu hình thì ném 403. */
    private void requireToken(String token) {
        if (serviceToken.isBlank() || token == null || !MessageDigest.isEqual(
                serviceToken.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
    }
}
