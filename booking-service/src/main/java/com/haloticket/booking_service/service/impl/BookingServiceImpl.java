package com.haloticket.booking_service.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.booking_service.dto.request.BookingCreateRequest;
import com.haloticket.booking_service.dto.request.BookingItemRequest;
import com.haloticket.booking_service.dto.response.BookingResponse;
import com.haloticket.booking_service.entity.Booking;
import com.haloticket.booking_service.entity.BookingItem;
import com.haloticket.booking_service.entity.OutboxEvent;
import com.haloticket.booking_service.entity.SeatReservation;
import com.haloticket.booking_service.enums.BookingStatus;
import com.haloticket.booking_service.enums.OutboxStatus;
import com.haloticket.booking_service.enums.SeatReservationStatus;
import com.haloticket.booking_service.repository.BookingRepository;
import com.haloticket.booking_service.repository.OutboxEventRepository;
import com.haloticket.booking_service.repository.SeatReservationRepository;
import com.haloticket.booking_service.service.BookingService;
import com.haloticket.booking_service.service.GaReservationService;
import com.haloticket.booking_service.service.VoucherPolicy;
import com.haloticket.booking_service.client.TicketServiceClient;
import com.haloticket.booking_service.service.OrderLimitValidator;
import com.haloticket.booking_service.service.OrderShapeValidator;
import com.haloticket.booking_service.dto.response.BookingDetailResponse;
import com.haloticket.booking_service.dto.response.TicketTypeDto;
import org.redisson.client.codec.StringCodec;

import com.haloticket.booking_service.client.EventServiceClient;
import com.haloticket.booking_service.dto.response.EventResponse;
import com.haloticket.booking_service.dto.response.VoucherResponse;
import com.haloticket.booking_service.dto.response.EventShowtimeDto;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBucket;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/** Cài đặt nghiệp vụ đặt vé: kiểm tra đơn, giữ ghế và tồn kho, tính tiền và voucher, lưu đơn kèm sự kiện outbox, và tra cứu đơn. */
@Service
@RequiredArgsConstructor
@Slf4j
public class BookingServiceImpl implements BookingService {

    private final BookingRepository bookingRepository;
    private final SeatReservationRepository seatReservationRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final RedissonClient redissonClient;
    private final StringRedisTemplate stringRedisTemplate;
    private final ObjectMapper objectMapper;
    private final EventServiceClient eventServiceClient;
    private final TicketServiceClient ticketServiceClient;
    private final GaReservationService gaReservationService;
    private final OrderLimitValidator orderLimitValidator;
    private final OrderShapeValidator orderShapeValidator;

    static void validateSaleWindow(BookingCreateRequest request, EventResponse event, LocalDateTime now) {
        EventShowtimeDto show = event.getShowtimes() == null ? null : event.getShowtimes().stream()
                .filter(s -> s.getId() != null && s.getId().equals(request.getShowtimeId())).findFirst().orElse(null);
        if (show == null && event.getShowtimes() != null && !event.getShowtimes().isEmpty()) {
            if (request.getShowtimeId() == null && event.getShowtimes().size() == 1) show = event.getShowtimes().get(0);
            else throw new ResponseStatusException(HttpStatus.CONFLICT, "INVALID_SHOWTIME");
        }
        var start = show != null && show.getSaleStartTime() != null ? show.getSaleStartTime() : event.getTicketSaleStartDate();
        var end = show != null && show.getSaleEndTime() != null ? show.getSaleEndTime() : event.getTicketSaleEndDate();
        checkDates(start, end, now);
        if (event.getTicketsSync() != null && "UNAVAILABLE".equals(event.getTicketsSync().status()))
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "TICKET_SERVICE_UNAVAILABLE");
        if (event.getTickets() == null) return;
        for (var item : request.getItems()) {
            var tier = event.getTickets().stream().filter(t -> t.id() != null && t.id().equals(item.getTicketTypeId()))
                    .findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "INVALID_TICKET_TYPE"));
            if (tier.showtimeId() != null && (show == null || !tier.showtimeId().equals(show.getId())))
                throw new ResponseStatusException(HttpStatus.CONFLICT, "INVALID_SHOWTIME");
            checkDates(tier.startSaleDate(), tier.endSaleDate(), now);
        }
    }

    private static void checkDates(LocalDateTime start, LocalDateTime end, LocalDateTime now) {
        if (start != null && now.isBefore(start))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "SHOWTIME_SALE_NOT_STARTED");
        if (end != null && !now.isBefore(end))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "SHOWTIME_SALE_ENDED");
    }

    /**
     * Tạo đơn đặt vé: kiểm tra hình dạng và giới hạn số vé, kiểm tra thời gian mở bán của suất chiếu, kiểm tra ghế trong Redis (có khóa phân tán Redisson),
     * tính tiền và áp voucher, lưu đơn {@code PENDING} hết hạn sau 15 phút, giữ tồn kho vé vào cổng tự do, giữ ghế trong Redis và ghi sự kiện outbox {@code BOOKING_CREATED}.
     * @param request thông tin đơn cần tạo
     * @return đơn vừa tạo
     * @throws IllegalArgumentException khi ghế đã bị người khác giữ
     * @throws ResponseStatusException HTTP 409 khi suất chiếu chưa mở bán hoặc đã hết hạn bán
     * @throws RuntimeException khi không lấy được khóa hoặc bị gián đoạn
     */
    @Override
    @Transactional
    public BookingResponse createBooking(BookingCreateRequest request) {
        String eventId = request.getEventId();
        // 422 INVALID_ORDER_ITEMS / DUPLICATE_SEAT_IDS / SEAT_COUNT_EXCEEDS_QUANTITY / SEAT_COUNT_MISMATCH: đơn không thể phát hành vé
        // sau thanh toán thì bị từ chối trước khi giữ bất cứ thứ gì
        orderShapeValidator.validate(request);
        // dòng vé vào cổng tự do được giữ theo tồn kho ở ticket-service; phần còn lại đi theo luồng từng ghế
        GaReservationService.Plan gaPlan = gaReservationService.plan(request);
        List<String> seatIds = gaPlan.seatIds();
        // 422 QUANTITY_OUT_OF_RANGE khi số lượng của một loại vé nhỏ hơn minPerOrder hoặc lớn hơn maxPerOrder
        orderLimitValidator.validate(request);

        EventResponse eventResp = eventServiceClient.getEventById(eventId);
        if (eventResp == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "EVENT_SALES_STATUS_UNAVAILABLE");
        if (eventResp.isOrganizerSalesPaused()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "EVENT_SALES_PAUSED");
        }
        validateSaleWindow(request, eventResp, LocalDateTime.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh")));

        // 1. lấy khóa phân tán Redisson theo sự kiện
        String lockKey = "lock:event:" + eventId + ":booking";
        RLock lock = redissonClient.getLock(lockKey);

        try {
            // chờ tối đa 3 giây để lấy khóa, tự nhả sau 5 giây để tránh
            // deadlock
            boolean stockOnlyOrder = gaPlan.hasGa() && !gaPlan.hasSeats();
            if (!stockOnlyOrder) {
                boolean isLocked = lock.tryLock(3, 5, TimeUnit.SECONDS);
                if (!isLocked) {
                    throw new RuntimeException("Khu vực đặt vé đang bận, vui lòng thử lại sau giây lát.");
                }
            }

            // 2. kiểm tra ghế còn trống trong Redis
            if (seatIds != null && !seatIds.isEmpty()) {
                String currentCustomerId = request.getCustomerId() != null ? request.getCustomerId() : "ANONYMOUS";
                String showtimePrefix = request.getShowtimeId() != null ? "showtime:" + request.getShowtimeId()
                        : "event:" + eventId;
                for (String seatId : seatIds) {
                    String seatHoldKey = "seat:hold:" + showtimePrefix + ":" + seatId;
                    RBucket<String> bucket = redissonClient.getBucket(seatHoldKey, new StringCodec());
                    if (bucket.isExists()) {
                        String heldBy = bucket.get();
                        if (!currentCustomerId.equals(heldBy)) {
                            if (heldBy != null && heldBy.startsWith("session_")) {
                                log.info("Seat {} held by session {}, allowing user {} to book it", seatId, heldBy,
                                        currentCustomerId);
                            } else {
                                boolean isOwnPendingBooking = false;
                                if (heldBy != null) {
                                    Optional<Booking> previousBooking = bookingRepository.findByIdForUpdate(heldBy);
                                    if (previousBooking.isPresent()
                                            && previousBooking.get().getStatus() == BookingStatus.PENDING
                                            && currentCustomerId.equals(previousBooking.get().getCustomerId())) {
                                        log.info("Seat {} held by previous pending booking {} of same customer {}, superseding old booking",
                                                seatId, heldBy, currentCustomerId);
                                        Booking oldBooking = previousBooking.get();
                                        oldBooking.setStatus(BookingStatus.CANCELLED);
                                        bookingRepository.save(oldBooking);
                                        isOwnPendingBooking = true;
                                    } else if (previousBooking.isEmpty()) {
                                        log.warn("Seat {} held by non-existent booking ID {} (likely rolled back transaction), clearing orphaned hold",
                                                seatId, heldBy);
                                        isOwnPendingBooking = true;
                                    }
                                }
                                if (!isOwnPendingBooking) {
                                    throw new IllegalArgumentException("Ghế " + seatId + " vừa mới được giữ bởi người dùng khác.");
                                }
                            }
                        }
                    }
                }
            }

            // 3. tạo bản ghi Booking trong CSDL, hết hạn sau 15 phút
            LocalDateTime now = LocalDateTime.now();
            LocalDateTime expiresAt = now.plusMinutes(15);
            String bookingCode = "HALO-" + System.currentTimeMillis();

            double subtotal = 0.0;
            List<BookingItem> bookingItems = new ArrayList<>();
            if (request.getItems() != null && !request.getItems().isEmpty()) {
                for (BookingItemRequest itemReq : request.getItems()) {
                    double itemSubtotal = (itemReq.getUnitPrice() != null ? itemReq.getUnitPrice() : 0.0)
                            * (itemReq.getQuantity() != null ? itemReq.getQuantity() : 1);
                    subtotal += itemSubtotal;
                    BookingItem bItem = BookingItem.builder()
                            .ticketTypeId(itemReq.getTicketTypeId())
                            .quantity(itemReq.getQuantity())
                            .unitPrice(itemReq.getUnitPrice() != null ? itemReq.getUnitPrice() : 0.0)
                            .subTotal(itemSubtotal)
                            .build();
                    bookingItems.add(bItem);
                }
            } else {
                subtotal = request.getTotalAmount() != null ? request.getTotalAmount() : 0.0;
            }

            double discountAmount = 0.0;
            if (request.getVoucherId() != null && !request.getVoucherId().isEmpty()) {
                List<VoucherResponse> vouchers = eventServiceClient.getVouchersByEventId(eventId);
                VoucherResponse appliedVoucher = null;
                if (vouchers != null) {
                    appliedVoucher = vouchers.stream()
                            .filter(v -> request.getVoucherId().equals(v.getId()))
                            .findFirst()
                            .orElse(null);
                }

                int orderTicketsCount = 0;
                if (request.getItems() != null && !request.getItems().isEmpty()) {
                    orderTicketsCount = request.getItems().stream().mapToInt(it -> it.getQuantity() != null ? it.getQuantity() : 1).sum();
                } else if (seatIds != null) {
                    orderTicketsCount = seatIds.size();
                }
                final String voucherBuyer = request.getCustomerId();
                final VoucherResponse voucherToApply = appliedVoucher;
                // bị từ chối kèm lý do (400) khi không áp dụng được; không bao giờ bị bỏ qua, để người mua không bị tính đủ tiền một cách bất ngờ
                discountAmount = VoucherPolicy.discountFor(appliedVoucher, orderTicketsCount, subtotal, request.getShowtimeId(),
                        LocalDateTime.now(),
                        () -> voucherBuyer == null || "ANONYMOUS".equals(voucherBuyer) ? 0L
                                : bookingRepository.countByCustomerIdAndVoucherId(voucherBuyer, voucherToApply.getId()));
            }

            double finalTotal = Math.max(0.0, subtotal - discountAmount);

            Booking booking = Booking.builder()
                    .bookingCode(bookingCode)
                    .customerId(request.getCustomerId() != null ? request.getCustomerId() : "ANONYMOUS")
                    .customerEmail(request.getCustomerEmail())
                    .customerName(request.getCustomerName())
                    .eventId(eventId)
                    .showtimeId(request.getShowtimeId())
                    .voucherId(request.getVoucherId())
                    .subtotal(subtotal)
                    .discountAmount(discountAmount)
                    .totalAmount(finalTotal)
                    .status(BookingStatus.PENDING)
                    .expiredAt(expiresAt)
                    .items(new ArrayList<>())
                    .build();

            for (BookingItem bItem : bookingItems) {
                bItem.setBooking(booking);
                booking.getItems().add(bItem);
            }

            Booking savedBooking = bookingRepository.save(booking);

            // 3b. giữ tồn kho vé vào cổng tự do; hết vé hoặc không khả dụng thì hoàn tác đơn này
            if (gaPlan.hasGa()) {
                gaReservationService.reserve(savedBooking.getId(), request, gaPlan, expiresAt);
                savedBooking.setGaReserved(true);
            }

            // 4. giữ ghế và đặt khóa giữ 15 phút trong Redis
            List<SeatReservation> reservations = new ArrayList<>();
            if (seatIds != null && !seatIds.isEmpty()) {
                for (String seatId : seatIds) {
                    SeatReservation reservation = SeatReservation.builder()
                            .booking(savedBooking)
                            .seatId(seatId)
                            .showtimeId(request.getShowtimeId())
                            .status(SeatReservationStatus.HOLDING)
                            .lockExpiresAt(expiresAt)
                            .build();
                    reservations.add(reservation);

                    // đặt khóa giữ ghế có thời hạn trong Redis (900 giây = 15 phút)
                    String showtimePrefix = request.getShowtimeId() != null ? "showtime:" + request.getShowtimeId()
                            : "event:" + eventId;
                    String seatHoldKey = "seat:hold:" + showtimePrefix + ":" + seatId;
                    stringRedisTemplate.opsForValue().set(seatHoldKey, savedBooking.getId(), 15, TimeUnit.MINUTES);
                    stringRedisTemplate.opsForSet().add(showtimePrefix + ":held_seats", seatId);
                }
                seatReservationRepository.saveAll(reservations);
            }

            // 5. lưu sự kiện Outbox (BOOKING_CREATED)
            try {
                Map<String, Object> eventPayload = new HashMap<>();
                eventPayload.put("bookingId", savedBooking.getId());
                eventPayload.put("bookingCode", savedBooking.getBookingCode());
                eventPayload.put("customerId", savedBooking.getCustomerId());
                eventPayload.put("eventId", savedBooking.getEventId());
                eventPayload.put("totalAmount", savedBooking.getTotalAmount());
                eventPayload.put("expiredAt",
                        savedBooking.getExpiredAt() != null ? savedBooking.getExpiredAt().toString() : null);
                eventPayload.put("seatIds", seatIds);

                OutboxEvent outboxEvent = OutboxEvent.builder()
                        .aggregateType("BOOKING")
                        .aggregateId(savedBooking.getId())
                        .eventType("BOOKING_CREATED")
                        .topic("haloticket.booking.created.v1")
                        .payload(objectMapper.writeValueAsString(eventPayload))
                        .status(OutboxStatus.PENDING)
                        .retryCount(0)
                        .build();

                outboxEventRepository.save(outboxEvent);
            } catch (Exception e) {
                log.error("Failed to create outbox event for booking {}", savedBooking.getId(), e);
            }

            log.info("Booking created successfully with Redisson Distributed Lock: bookingCode={}, id={}", bookingCode,
                    savedBooking.getId());

            return BookingResponse.builder()
                    .id(savedBooking.getId())
                    .bookingCode(savedBooking.getBookingCode())
                    .customerId(savedBooking.getCustomerId())
                    .customerName(savedBooking.getCustomerName())
                    .customerEmail(savedBooking.getCustomerEmail())
                    .eventId(savedBooking.getEventId())
                    .totalAmount(savedBooking.getTotalAmount())
                    .status(savedBooking.getStatus())
                    .expiredAt(savedBooking.getExpiredAt())
                    .build();

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Quá trình xử lý khóa đặt vé bị gián đoạn", e);
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /**
     * Lấy đơn theo id, hoặc theo mã đơn nếu không có id khớp. Việc kiểm tra quyền xem do tầng controller đảm nhiệm.
     * @param idOrCode id hoặc mã hiển thị của đơn
     * @return thông tin đơn
     * @throws ResponseStatusException HTTP 404 {@code BOOKING_NOT_FOUND} khi không có đơn
     */
    @Override
    @Transactional(readOnly = true)
    public BookingResponse getBookingById(String idOrCode) {
        Booking booking = bookingRepository.findById(idOrCode)
                .or(() -> bookingRepository.findByBookingCode(idOrCode))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "BOOKING_NOT_FOUND"));

        return BookingResponse.builder()
                .id(booking.getId())
                .bookingCode(booking.getBookingCode())
                .customerId(booking.getCustomerId())
                .customerName(booking.getCustomerName())
                .customerEmail(booking.getCustomerEmail())
                .eventId(booking.getEventId())
                .totalAmount(booking.getTotalAmount())
                .status(booking.getStatus())
                .expiredAt(booking.getExpiredAt())
                .build();
    }

    /**
     * Lấy chi tiết đơn theo mã đơn (hoặc id) kèm tên loại vé lấy từ ticket-service; không lấy được tên thì dùng "Vé sự kiện".
     * Đơn của người khác trả 404 giống đơn không tồn tại.
     * @param bookingCode mã hiển thị hoặc id của đơn
     * @param customerId mã người mua đang gọi, phải là chủ đơn
     * @return chi tiết đơn
     * @throws ResponseStatusException HTTP 404 {@code BOOKING_NOT_FOUND} khi không có đơn hoặc không phải của người gọi
     */
    @Override
    @Transactional(readOnly = true)
    public BookingDetailResponse getBookingByCode(String bookingCode, String customerId) {
        Booking booking = bookingRepository.findByBookingCode(bookingCode)
                .or(() -> bookingRepository.findById(bookingCode))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "BOOKING_NOT_FOUND"));

        if (booking.getCustomerId() == null || !booking.getCustomerId().equals(customerId)) {
            // trả 404 thay vì 403 để không dò được mã đơn
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "BOOKING_NOT_FOUND");
        }

        Map<String, String> typeNames = new HashMap<>();
        List<BookingDetailResponse.BookingItemDetailResponse> itemDetails = new ArrayList<>();
        if (booking.getItems() != null) {
            for (BookingItem item : booking.getItems()) {
                String typeName = typeNames.computeIfAbsent(item.getTicketTypeId(), id -> {
                    try {
                        TicketTypeDto dto = ticketServiceClient.getTicketTypeById(id);
                        if (dto != null && dto.getName() != null && !dto.getName().isBlank()) {
                            return dto.getName();
                        }
                    } catch (Exception e) {
                        log.warn("Could not fetch ticket type name for id {}: {}", id, e.getMessage());
                    }
                    return "Vé sự kiện";
                });

                itemDetails.add(BookingDetailResponse.BookingItemDetailResponse.builder()
                        .ticketTypeId(item.getTicketTypeId())
                        .ticketTypeName(typeName)
                        .quantity(item.getQuantity())
                        .unitPrice(item.getUnitPrice())
                        .build());
            }
        }

        return BookingDetailResponse.builder()
                .id(booking.getId())
                .bookingCode(booking.getBookingCode())
                .status(booking.getStatus())
                .eventId(booking.getEventId())
                .showtimeId(booking.getShowtimeId())
                .totalAmount(booking.getTotalAmount())
                .createdAt(booking.getCreatedAt())
                .items(itemDetails)
                .build();
    }
}
