package com.haloticket.payment_service.service.impl;

import com.haloticket.payment_service.dto.request.PayoutCreateRequest;
import com.haloticket.payment_service.dto.response.PayoutResponse;
import com.haloticket.payment_service.entity.Payout;
import com.haloticket.payment_service.enums.PayoutStatus;
import com.haloticket.payment_service.repository.PayoutRepository;
import com.haloticket.payment_service.repository.PayoutReconciliationRepository;
import com.haloticket.payment_service.entity.OrganizerPayoutAccount;
import com.haloticket.payment_service.repository.OrganizerPayoutAccountRepository;
import com.haloticket.payment_service.repository.PayoutQuoteRepository;
import com.haloticket.payment_service.client.EventServiceClient;
import com.haloticket.payment_service.client.EventServiceClient.PayoutEventMetadata;
import com.haloticket.payment_service.client.UserServiceClient;
import com.haloticket.payment_service.client.BookingServiceClient;
import com.haloticket.payment_service.repository.OutboxEventRepository;
import com.haloticket.payment_service.dto.response.EventFinanceSource;
import com.haloticket.payment_service.dto.response.BookingFinanceFacts;
import com.haloticket.payment_service.dto.response.OrganizerFinanceResponse;
import com.haloticket.payment_service.dto.response.PayoutQuoteResponse;
import com.haloticket.payment_service.dto.response.OrganizerCashFlowResponse;
import com.haloticket.payment_service.entity.PayoutQuote;
import com.haloticket.payment_service.entity.PayoutReconciliation;
import com.haloticket.payment_service.service.PayoutService;
import com.haloticket.payment_service.service.PayoutTransferQr;
import com.haloticket.payment_service.entity.OutboxEvent;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.stream.Collectors;

/**
 * Cài đặt nghiệp vụ rút tiền của organizer. Chỉ hỗ trợ loại {@code FINAL_SETTLEMENT}: sau khi sự kiện kết thúc,
 * organizer rút toàn bộ số tiền khả dụng = thu - phí nền tảng (5%) - hoàn tiền - tiền giữ - đã chi - đang xử lý.
 * Dữ liệu sự kiện lấy từ event-service, booking từ booking-service, danh tính organizer từ user-service.
 */
@Service
@RequiredArgsConstructor
public class PayoutServiceImpl implements PayoutService {

    private static final String WITHDRAWAL_TYPE = "FINAL_SETTLEMENT";
    private static final int PLATFORM_FEE_PERCENT = 5;

    private final PayoutRepository payoutRepository;
    private final PayoutReconciliationRepository reconciliationRepository;
    private final OrganizerPayoutAccountRepository accountRepository;
    private final EventServiceClient eventServiceClient;
    private final UserServiceClient userServiceClient;
    private final BookingServiceClient bookingServiceClient;
    private final OutboxEventRepository outboxEventRepository;
    private final PayoutQuoteRepository quoteRepository;

    /** Lấy mã người dùng organizer từ token; ném 403 nếu không xác định được danh tính. */
    @Override
    public String resolveOrganizerId(String authorization) {
        var identity = organizerIdentity(authorization);
        if (identity.userId() == null || identity.userId().isBlank()) throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.FORBIDDEN, "Organizer identity is unavailable");
        return identity.userId();
    }

    /** Gọi user-service lấy thông tin organizer. Danh tính rỗng thì ném 403, lỗi gọi dịch vụ thì ném 503. */
    private com.haloticket.payment_service.dto.response.OrganizerEligibilityResponse organizerIdentity(String authorization) {
        try {
            var identity = userServiceClient.getOrganizerEligibility(authorization);
            if (identity == null) throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.FORBIDDEN, "Organizer identity is unavailable");
            return identity;
        } catch (org.springframework.web.server.ResponseStatusException exception) { throw exception; }
        catch (Exception exception) { throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "Organizer identity lookup unavailable"); }
    }

    /** Kiểm tra organizer đã được xác minh (KYC) và đúng là người đang đăng nhập. */
    private boolean isVerifiedOrganizer(String organizerId, String authorization) {
        var identity = organizerIdentity(authorization);
        return identity.eligible() && organizerId.equals(identity.userId());
    }

    /** Ném 403 {@code KYC_REQUIRED} nếu organizer chưa được xác minh. */
    private void requireVerifiedOrganizer(String organizerId, String authorization) {
        if (!isVerifiedOrganizer(organizerId, authorization)) throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.FORBIDDEN, "KYC_REQUIRED");
    }

    /**
     * Tạo yêu cầu rút tiền. Kiểm tra đầu vào và khóa idempotency (cùng khóa và cùng nội dung thì trả yêu cầu cũ,
     * khác nội dung thì 409), khóa báo giá và tài khoản nhận tiền, đối chiếu báo giá với số liệu tài chính hiện tại,
     * rồi lưu yêu cầu {@code PENDING} cùng ảnh chụp các thông số và đánh dấu báo giá đã dùng.
     *
     * @param organizerId mã organizer
     * @param authorization header xác thực để gọi các dịch vụ khác
     * @param request thông tin yêu cầu gồm sự kiện, loại, báo giá, phiên bản tài khoản và số tiền
     * @param idempotencyKey khóa chống gửi trùng, bắt buộc
     * @return yêu cầu rút tiền vừa tạo hoặc yêu cầu đã tạo trước đó
     * @throws org.springframework.web.server.ResponseStatusException 400 khi đầu vào sai, 403 khi chưa KYC, 409 khi báo giá hoặc tài khoản không còn khớp hoặc số tiền khả dụng đã đổi
     */
    @Override
    @Transactional
    public PayoutResponse requestPayout(String organizerId, String authorization, PayoutCreateRequest request, String idempotencyKey) {
        if (request == null || request.getEventId() == null || request.getType() == null || request.getQuoteId() == null ||
                request.getAccountVersion() == null || request.getRequestedAmount() == null || request.getRequestedAmount() <= 0)
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST, "Invalid payout request");
        if (idempotencyKey == null || idempotencyKey.isBlank()) throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.BAD_REQUEST, "Idempotency-Key is required");
        requireVerifiedOrganizer(organizerId, authorization);
        var existing = payoutRepository.findByIdempotencyKeyForUpdate(idempotencyKey);
        if (existing.isPresent()) {
            Payout payout = existing.get();
            if (!organizerId.equals(payout.getOrganizerUserId()) || !request.getEventId().equals(payout.getEventId()) ||
                    !request.getType().equals(payout.getRequestType()) || !request.getQuoteId().equals(payout.getQuoteId()) ||
                    requestedAmount(payout) != request.getRequestedAmount())
                throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,
                        "Idempotency-Key was already used for a different request");
            return mapToResponse(payout);
        }
        requireWithdrawalType(request.getType());
        PayoutQuote quote = quoteRepository.findForUpdate(request.getQuoteId()).orElseThrow(() -> new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.CONFLICT, "Quote not found or expired"));
        if (!organizerId.equals(quote.getOrganizerUserId()) || !request.getEventId().equals(quote.getEventId()) ||
                !request.getType().equals(quote.getRequestType()) || !Boolean.FALSE.equals(quote.getConsumed()) ||
                quote.getExpiresAt().isBefore(java.time.LocalDateTime.now()) || !quote.getAccountVersion().equals(request.getAccountVersion()) ||
                !quote.getRequestAmount().equals(request.getRequestedAmount()))
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,
                    "Quote is stale or does not match this request");
        var account = accountRepository.findForUpdate(organizerId).orElseThrow(() -> new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.CONFLICT, "Payout account required"));
        if (!account.hasBankDetails() ||
                !account.getAccountVersion().equals(quote.getAccountVersion()))
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT, "Payout account changed or incomplete");
        // Khóa tài khoản organizer giúp tuần tự hóa các lần rút, kể cả sự kiện chưa có dòng đối soát lịch sử.
        OrganizerFinanceResponse.EventFinanceItem current = getOrganizerFinance(organizerId, authorization).getItems().stream()
                .filter(i -> request.getEventId().equals(i.getEventId())).findFirst().orElseThrow(() -> new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.NOT_FOUND));
        if (current.getEligibility().getReasonCodes().contains("ORGANIZER_SUSPENDED")) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT, "ORGANIZER_SUSPENDED");
        }
        if (!current.getEligibility().isEligible()
                || request.getRequestedAmount() != Long.parseLong(current.getAvailableAmount())
                || !quote.getGrossSnapshot().equals(Long.valueOf(current.getGrossCollected()))
                || !quote.getPlatformFeesSnapshot().equals(Long.valueOf(current.getPlatformFees())))
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT, "Available amount changed");
        Payout saved = payoutRepository.save(Payout.builder().eventId(request.getEventId()).organizerUserId(organizerId)
                .grossAmount(quote.getGrossSnapshot().doubleValue()).platformFee(quote.getPlatformFeesSnapshot().doubleValue())
                .netAmount(request.getRequestedAmount().doubleValue()).requestedAmountVnd(request.getRequestedAmount())
                .requestType(request.getType()).idempotencyKey(idempotencyKey).quoteId(quote.getId())
                .accountVersion(account.getAccountVersion()).accountHolderSnapshot(account.getAccountHolder())
                .accountNumberSnapshot(account.getAccountNumber()).bankNameSnapshot(account.getBankName())
                .advanceRateSnapshot(quote.getAdvanceRateSnapshot()).policyVersionSnapshot(quote.getPolicyVersionSnapshot())
                .policyScopeSnapshot(quote.getPolicyScopeSnapshot()).availableAmountSnapshot(quote.getAvailableAmount())
                .advanceBaseSnapshot(quote.getAdvanceBaseSnapshot()).advanceLimitSnapshot(quote.getAdvanceLimitSnapshot())
                .paidAmountSnapshot(quote.getPaidAmountSnapshot()).reservedAmountSnapshot(quote.getReservedAmountSnapshot())
                .status(PayoutStatus.PENDING).build());
        quote.setConsumed(true);
        quoteRepository.save(quote);
        enqueueChange(saved, "REQUESTED");
        return mapToResponse(saved);
    }

    /**
     * Tính tài chính của organizer cho từng sự kiện mình sở hữu: tiền thu, phí nền tảng, hoàn tiền, tiền giữ,
     * đã chi và đang xử lý. Số khả dụng chỉ khác 0 khi sự kiện đã kết thúc, không bị hủy và số thu khớp với booking.
     * Kèm các mã lý do khi chưa đủ điều kiện rút.
     *
     * @param organizerId mã organizer
     * @param authorization header xác thực
     * @return tổng hợp và danh sách từng sự kiện
     */
    @Override
    public OrganizerFinanceResponse getOrganizerFinance(String organizerId, String authorization) {
        var events = eventServiceClient.getMyEvents(authorization).stream()
                .filter(event -> event.getOrganizer() != null && organizerId.equals(event.getOrganizer().getUserId()))
                .toList();
        var sources = financeSources(events.stream().map(EventFinanceSource::getId).toList(), authorization);
        var identity = organizerIdentity(authorization);
        boolean organizerVerified = identity.eligible() && organizerId.equals(identity.userId());
        var bank = accountRepository.findByOrganizerUserId(organizerId);
        boolean hasAccount = bank.filter(OrganizerPayoutAccount::hasBankDetails).isPresent();
        boolean staleIdentity = bank.map(a -> a.getIdentityVersion() != null
                && !a.getIdentityVersion().equals(identity.identityVersion())).orElse(false);
        var allPayouts = payoutRepository.findByOrganizerUserId(organizerId);
        var payoutsByEvent = allPayouts.stream().filter(row -> row.getEventId() != null)
                .collect(Collectors.groupingBy(Payout::getEventId));
        var reconciliations = reconciliationRepository.findAllByOrganizerUserId(organizerId).stream()
                .collect(Collectors.toMap(PayoutReconciliation::getEventId, row -> row));
        List<OrganizerFinanceResponse.EventFinanceItem> items = new ArrayList<>();
        for (EventFinanceSource event : events) {
            PayoutReconciliation rec = reconciliations.get(event.getId());
            FinanceSource source = sources.get(event.getId());
            long gross = source.grossCollected();
            long fees = rec != null && rec.getConfirmedAt() != null && rec.getGrossCollected() == gross
                    ? rec.getPlatformFees() : Math.round(gross * (PLATFORM_FEE_PERCENT / 100.0));
            long refunds = source.refunds();
            long held = (rec == null ? 0 : rec.getHeldAmount()) + source.pendingRefunds();
            List<Payout> payouts = payoutsByEvent.getOrDefault(event.getId(), List.of());
            long paid = payouts.stream().filter(p -> p.getStatus() == PayoutStatus.COMPLETED)
                    .mapToLong(this::requestedAmount).sum();
            long processing = payouts.stream().filter(p -> List.of(PayoutStatus.PENDING, PayoutStatus.APPROVED,
                    PayoutStatus.PROCESSING, PayoutStatus.NEEDS_VERIFICATION, PayoutStatus.DISPUTE).contains(p.getStatus()))
                    .mapToLong(this::requestedAmount).sum();
            boolean sourceMatchesBooking = gross == source.paidBookingAmount();
            boolean ended = event.getEndTime() != null && !event.getEndTime().isAfter(LocalDateTime.now());
            boolean cancelled = "CANCELLED".equals(event.getEventStatus());
            long available = ended && !cancelled && sourceMatchesBooking
                    ? Math.max(0, gross - fees - refunds - held - paid - processing) : 0;
            List<String> reasons = new ArrayList<>();
            if (cancelled) reasons.add("EVENT_CANCELLED");
            else if (!ended) reasons.add("EVENT_NOT_ENDED");
            if (!sourceMatchesBooking) reasons.add("PAYMENT_BOOKING_MISMATCH");
            if (!hasAccount) reasons.add("PAYOUT_ACCOUNT_MISSING");
            if (staleIdentity || !organizerVerified) reasons.add("IDENTITY_VERIFICATION_REQUIRED");
            if (event.isOrganizerSuspended()) reasons.add("ORGANIZER_SUSPENDED");
            if (available <= 0) reasons.add("NO_AVAILABLE_FUNDS");
            var eligibility = OrganizerFinanceResponse.Eligibility.builder().eligible(reasons.isEmpty()).reasonCodes(reasons).build();
            items.add(OrganizerFinanceResponse.EventFinanceItem.builder().eventId(event.getId()).title(event.getTitle())
                    .imageUrl(event.getBannerUrl() != null ? event.getBannerUrl() : event.getThumbnailUrl())
                    .endAt(event.getEndTime() == null ? null : event.getEndTime().toString())
                    .grossCollected(Long.toString(gross)).platformFees(Long.toString(fees)).refunds(Long.toString(refunds))
                    .heldAmount(Long.toString(held)).availableAmount(Long.toString(available)).paidAmount(Long.toString(paid))
                    .processingAmount(Long.toString(processing))
                    .reconciliationStatus(sourceMatchesBooking ? "CONFIRMED" : "SOURCE_MISMATCH")
                    .eligibility(eligibility)
                    .eligibilityByType(Map.of(WITHDRAWAL_TYPE, eligibility))
                    .maximumAdvanceAmount("0").build());
        }
        long gross = items.stream().mapToLong(i -> Long.parseLong(i.getGrossCollected())).sum();
        long fees = items.stream().mapToLong(i -> Long.parseLong(i.getPlatformFees())).sum();
        long refunds = items.stream().mapToLong(i -> Long.parseLong(i.getRefunds())).sum();
        long held = items.stream().mapToLong(i -> Long.parseLong(i.getHeldAmount())).sum();
        long available = items.stream().mapToLong(i -> Long.parseLong(i.getAvailableAmount())).sum();
        long paid = items.stream().mapToLong(i -> Long.parseLong(i.getPaidAmount())).sum();
        long processing = allPayouts.stream().filter(p ->
                List.of(PayoutStatus.PENDING, PayoutStatus.APPROVED, PayoutStatus.PROCESSING, PayoutStatus.NEEDS_VERIFICATION, PayoutStatus.DISPUTE).contains(p.getStatus()))
                .mapToLong(this::requestedAmount).sum();
        return OrganizerFinanceResponse.builder().items(items).grossCollected(Long.toString(gross)).platformFees(Long.toString(fees))
                .refunds(Long.toString(refunds)).heldAmount(Long.toString(held)).availableAmount(Long.toString(available))
                .paidAmount(Long.toString(paid)).processingAmount(Long.toString(processing)).build();
    }

    /** Thống kê dòng tiền theo ngày cho mọi sự kiện của organizer. */
    @Override
    public OrganizerCashFlowResponse getOrganizerAnalytics(String organizerId, String authorization, LocalDate from, LocalDate to) {
        return getOrganizerAnalytics(organizerId, authorization, from, to, null);
    }

    /**
     * Thống kê dòng tiền theo ngày trong khoảng {@code from} đến {@code to} (tối đa 366 ngày), có thể giới hạn theo một sự kiện.
     * Tiền thu tính theo ngày xác nhận thanh toán, tiền hoàn theo ngày cập nhật hoàn tiền đã hoàn tất.
     * Nguồn dữ liệu lỗi hoặc không nhất quán thì trả 503, quá 100000 booking thì trả 422.
     *
     * @param organizerId mã organizer
     * @param authorization header xác thực
     * @param from ngày bắt đầu
     * @param to ngày kết thúc (bao gồm)
     * @param eventId mã sự kiện cần lọc; {@code null} hoặc rỗng là tất cả
     * @return chuỗi dòng tiền theo ngày và tổng hợp
     * @throws org.springframework.web.server.ResponseStatusException 400, 404, 422 hoặc 503 tùy nguyên nhân
     */
    @Override
    public OrganizerCashFlowResponse getOrganizerAnalytics(String organizerId, String authorization, LocalDate from, LocalDate to, String eventId) {
        if (from == null || to == null || to.isBefore(from)) throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.BAD_REQUEST, "from and to are required and to must not precede from");
        if (ChronoUnit.DAYS.between(from, to) + 1 > 366) throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.BAD_REQUEST, "Analytics range cannot exceed 366 days");

        LocalDateTime fromDateTime = from.atStartOfDay();
        LocalDateTime toExclusive = to.plusDays(1).atStartOfDay();
        Map<LocalDate, long[]> daily = new LinkedHashMap<>();
        for (LocalDate day = from; !day.isAfter(to); day = day.plusDays(1)) daily.put(day, new long[2]);

        List<EventFinanceSource> events;
        try {
            events = eventServiceClient.getMyEvents(authorization);
        } catch (Exception failure) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                    "Organizer event source is unavailable");
        }
        if (events == null) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                "Organizer event source returned no ownership data");

        List<EventFinanceSource> selectedEvents = new ArrayList<>();
        boolean selectedEventOwned = false;
        for (EventFinanceSource event : events) {
            if (event == null || event.getId() == null) {
                throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                        "Organizer event ownership facts are inconsistent");
            }
            // Nháp đăng ký ban tổ chức mới chưa gắn primaryOrganizerId nên chưa thể phát sinh đơn hàng hay hoàn tiền.
            if (event.getOrganizer() == null && "DRAFT".equals(event.getEventStatus())) {
                continue;
            }
            if (event.getOrganizer() == null || !organizerId.equals(event.getOrganizer().getUserId())) {
                throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                        "Organizer event ownership facts are inconsistent");
            }
            if (eventId == null || eventId.isBlank() || eventId.equals(event.getId())) {
                selectedEvents.add(event);
                if (eventId != null && eventId.equals(event.getId())) selectedEventOwned = true;
            }
        }
        if (eventId != null && !eventId.isBlank() && !selectedEventOwned) throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND, "Organizer event not found");

        LinkedHashSet<String> bookingIds = new LinkedHashSet<>();
        var selectedIds = selectedEvents.stream().map(EventFinanceSource::getId).toList();
        for (var facts : loadBookingFacts(selectedIds, authorization).values()) {
            bookingIds.addAll(facts.paidBookingIds());
            if (bookingIds.size() > 100_000) throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY, "Organizer analytics exceeds the 100000-booking source limit");
        }

        long undatedRefunds = 0;
        List<String> ownedBookings = new ArrayList<>(bookingIds);
        for (int offset = 0; offset < ownedBookings.size(); offset += 10_000) {
            List<String> batch = ownedBookings.subList(offset, Math.min(offset + 10_000, ownedBookings.size()));
            List<OutboxEventRepository.DailyCashFlowFact> facts;
            try {
                facts = outboxEventRepository.findDailyCashFlowFactsByBookingIds(batch, fromDateTime, toExclusive);
            } catch (Exception failure) {
                throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                        "Confirmed payment analytics are unavailable");
            }
            if (facts == null) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                    "Confirmed payment analytics returned no result");
            for (OutboxEventRepository.DailyCashFlowFact fact : facts) {
                if (fact.getDate() == null) {
                    undatedRefunds += fact.getUndatedCompletedRefundCount() == null ? 0 : fact.getUndatedCompletedRefundCount();
                    continue;
                }
                long[] totals = daily.get(fact.getDate());
                if (totals == null) continue;
                totals[0] += fact.getGrossAmount() == null ? 0 : fact.getGrossAmount();
                totals[1] += fact.getRefundAmount() == null ? 0 : fact.getRefundAmount();
            }
        }

        List<OrganizerCashFlowResponse.DailyCashFlow> series = daily.entrySet().stream().map(entry ->
                OrganizerCashFlowResponse.DailyCashFlow.builder().date(entry.getKey())
                        .grossAmount(Long.toString(entry.getValue()[0])).refundAmount(Long.toString(entry.getValue()[1]))
                        .netCashFlow(Long.toString(entry.getValue()[0] - entry.getValue()[1])).build()).toList();
        long gross = daily.values().stream().mapToLong(values -> values[0]).sum();
        long refunds = daily.values().stream().mapToLong(values -> values[1]).sum();
        String refundNote = undatedRefunds > 0
                ? "No dated refund amount is included unless refunds.status is COMPLETED and refunds.updated_at is in range; " +
                        undatedRefunds + " completed refund row(s) without updated_at were found across the selected bookings."
                : "Refund amounts are included only when refunds.status is COMPLETED and refunds.updated_at falls in the selected dates; no undated completed refunds were found for the selected bookings.";
        return OrganizerCashFlowResponse.builder().from(from.toString()).to(to.toString()).series(series)
                .grossAmount(Long.toString(gross)).refundAmount(Long.toString(refunds)).netCashFlow(Long.toString(gross - refunds))
                .refundDataAvailable(refunds > 0)
                .undatedCompletedRefundCount(undatedRefunds)
                .refundDateNote(refundNote)
                .build();
    }

    /**
     * Tạo báo giá rút tiền cho một sự kiện. Chỉ loại {@code FINAL_SETTLEMENT}, và số tiền phải bằng đúng số khả dụng;
     * sai thì thêm mã lý do vào kết quả.
     *
     * @param organizerId mã organizer
     * @param authorization header xác thực
     * @param eventId mã sự kiện
     * @param type loại rút tiền
     * @param requestedAmount số tiền muốn rút; {@code null} nghĩa là toàn bộ số khả dụng
     * @return báo giá, kèm mã lý do nếu chưa đủ điều kiện
     */
    @Override
    public PayoutQuoteResponse quotePayout(String organizerId, String authorization, String eventId, String type, Long requestedAmount) {
        requireWithdrawalType(type);
        OrganizerFinanceResponse.EventFinanceItem item = getOrganizerFinance(organizerId, authorization).getItems().stream()
                .filter(i -> eventId.equals(i.getEventId())).findFirst().orElseThrow(() -> new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.NOT_FOUND, "Event not found for organizer"));
        var account = accountRepository.findByOrganizerUserId(organizerId).orElse(null);
        List<String> reasons = new ArrayList<>(item.getEligibility().getReasonCodes());
        if (reasons.contains("IDENTITY_VERIFICATION_REQUIRED")) reasons.add("KYC_REQUIRED");
        long available = Long.parseLong(item.getAvailableAmount());
        long requested = requestedAmount == null ? available : requestedAmount;
        if (requested != available) reasons.add("FINAL_SETTLEMENT_MUST_USE_FULL_AVAILABLE_AMOUNT");
        return persistQuote(organizerId, eventId, type, requested, available, account, item, reasons, "Theo chính sách vận hành");
    }

    /** Ném 400 nếu loại rút tiền không phải {@code FINAL_SETTLEMENT}. */
    private void requireWithdrawalType(String type) {
        if (!WITHDRAWAL_TYPE.equals(type)) throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.BAD_REQUEST, "Unsupported payout type");
    }

    /**
     * Dựng báo giá và chỉ lưu bản ghi {@code PayoutQuote} (hiệu lực 10 phút) khi không còn lý do chặn.
     * Chỉ cần tài khoản đã lưu ở bước gửi. Admin kiểm tra trước khi duyệt.
     */
    private PayoutQuoteResponse persistQuote(String userId, String eventId, String type, long requested, long maximum,
            com.haloticket.payment_service.entity.OrganizerPayoutAccount account,
            OrganizerFinanceResponse.EventFinanceItem item, List<String> reasons, String processingTime) {
        long version = account == null || account.getAccountVersion() == null ? 0L : account.getAccountVersion();
        if ((account == null || !account.hasBankDetails()) && !reasons.contains("PAYOUT_ACCOUNT_MISSING"))
            reasons.add("PAYOUT_ACCOUNT_MISSING");
        boolean eligible = reasons.isEmpty();
        var expires = java.time.LocalDateTime.now().plusMinutes(10);
        String id = java.util.UUID.randomUUID().toString();
        if (eligible) quoteRepository.save(PayoutQuote.builder().id(id).organizerUserId(userId).eventId(eventId).requestType(type)
                .requestAmount(requested).availableAmount(Long.parseLong(item.getAvailableAmount()))
                .grossSnapshot(Long.parseLong(item.getGrossCollected())).platformFeesSnapshot(Long.parseLong(item.getPlatformFees()))
                .advanceRateSnapshot(0).policyVersionSnapshot(0L).policyScopeSnapshot("GLOBAL")
                .advanceBaseSnapshot(0L).advanceLimitSnapshot(0L)
                .paidAmountSnapshot(Long.parseLong(item.getPaidAmount())).reservedAmountSnapshot(Long.parseLong(item.getProcessingAmount()))
                .accountVersion(version).expiresAt(expires).consumed(false).build());
        return PayoutQuoteResponse.builder().quoteId(eligible ? id : null).eventId(eventId).type(type).expiresAt(expires)
                .accountVersion(version).grossAmount(item.getGrossCollected()).deductions(Long.toString(Long.parseLong(item.getPlatformFees())
                        + Long.parseLong(item.getRefunds()) + Long.parseLong(item.getHeldAmount())))
                .availableAmount(item.getAvailableAmount()).maximumAmount(Long.toString(maximum)).payoutFee("0")
                .expectedTransferAmount(Long.toString(Math.max(0, requested))).eligible(eligible).reasonCodes(reasons)
                .processingTime(processingTime).account(account == null ? null : PayoutQuoteResponse.Account.builder()
                        .accountHolder(account.getAccountHolder()).maskedAccountNumber(mask(account.getAccountNumber()))
                        .bankName(account.getBankName()).build()).build();
    }

    /**
     * Tính số liệu tài chính nguồn của sự kiện: lấy danh sách booking đã thanh toán từ booking-service, rồi cộng
     * tiền thu, tiền hoàn và tiền đang hoàn từ các sự kiện thanh toán đã xác nhận. Không có booking thì trả 0.
     * Dữ liệu không nhất quán thì 409, quá 100000 booking thì 422, lỗi dịch vụ thì 503.
     *
     * @param eventId mã sự kiện
     * @param authorization header xác thực
     * @return số liệu nguồn của sự kiện
     */
    @Override
    public PayoutService.FinanceSource getFinanceSource(String eventId, String authorization) {
        return financeSources(List.of(eventId), authorization).get(eventId);
    }

    private Map<String, BookingFinanceFacts> loadBookingFacts(List<String> ids, String authorization) {
        Map<String, BookingFinanceFacts> result = new LinkedHashMap<>();
        try {
            for (int i = 0; i < ids.size(); i += 500) {
                var batch = ids.subList(i, Math.min(i + 500, ids.size()));
                var remaining = new HashSet<>(batch);
                var rows = batch.size() == 1
                        ? List.of(bookingServiceClient.getFinanceFacts(batch.get(0), authorization))
                        : bookingServiceClient.getFinanceFactsBatch(batch, authorization);
                for (var row : rows) {
                    if (!remaining.remove(row.eventId()) || row.paidBookingIds() == null
                            || result.putIfAbsent(row.eventId(), row) != null) {
                        throw new IllegalStateException("Inconsistent booking facts");
                    }
                }
                if (!remaining.isEmpty()) throw new IllegalStateException("Incomplete booking facts");
            }
            return result;
        } catch (Exception failure) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                    "Organizer booking finance facts are unavailable", failure);
        }
    }

    private Map<String, FinanceSource> financeSources(List<String> ids, String authorization) {
        var bookings = loadBookingFacts(ids, authorization);
        try {
            Map<String, String> owners = new HashMap<>();
            for (var row : bookings.values()) {
                if (row.paidBookingIds().size() > 100_000) throw new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY, "Event payment source exceeds supported limit");
                for (String id : row.paidBookingIds()) {
                    if (id == null || owners.putIfAbsent(id, row.eventId()) != null)
                        throw new IllegalStateException("Invalid booking ownership");
                }
            }
            var bookingIds = new ArrayList<>(owners.keySet());
            var end = LocalDateTime.now().plusDays(1);
            Map<String, List<OutboxEventRepository.SuccessfulPaymentFact>> byEvent = new HashMap<>();
            for (int i = 0; i < bookingIds.size(); i += 10_000) {
                var batch = bookingIds.subList(i, Math.min(i + 10_000, bookingIds.size()));
                var rows = outboxEventRepository.findSuccessfulPaymentFactsByBookingIds(batch,
                        LocalDateTime.of(2000, 1, 1, 0, 0), end);
                for (var row : rows) {
                    String eventId = owners.get(row.getBookingId());
                    if (eventId == null) throw new IllegalStateException("Unrecognized payment source");
                    byEvent.computeIfAbsent(eventId, key -> new ArrayList<>()).add(row);
                }
            }
            Map<String, FinanceSource> result = new HashMap<>();
            for (var row : bookings.values()) {
                var facts = byEvent.getOrDefault(row.eventId(), List.of());
                long gross = facts.stream().mapToLong(f -> f.getRevenue() == null ? 0L : Math.round(f.getRevenue())).sum();
                long refunds = facts.stream().mapToLong(f -> f.getRefunds() == null ? 0L : Math.round(f.getRefunds())).sum();
                long pending = facts.stream().mapToLong(f -> f.getPendingRefunds() == null ? 0L : Math.round(f.getPendingRefunds())).sum();
                result.put(row.eventId(), new FinanceSource(gross, refunds, row.paidBookingAmount(), pending));
            }
            return result;
        } catch (org.springframework.web.server.ResponseStatusException exception) { throw exception; }
        catch (Exception exception) { throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                "Payment source unavailable"); }
    }

    /** Che số tài khoản, chỉ giữ 4 chữ số cuối. */
    private String mask(String accountNumber) {
        if (accountNumber == null || accountNumber.length() < 4) return "••••";
        return "••••" + accountNumber.substring(accountNumber.length() - 4);
    }

    /** Lấy số tiền yêu cầu (VND) của lệnh rút; lệnh cũ chưa có thì lấy từ số tiền net làm tròn. */
    private long requestedAmount(Payout payout) {
        if (payout.getRequestedAmountVnd() != null) return payout.getRequestedAmountVnd();
        return payout.getNetAmount() == null ? 0L : Math.round(payout.getNetAmount());
    }
    /** Đổi số nguyên sang chuỗi, giữ {@code null}. */
    private String asString(Long amount) { return amount == null ? null : Long.toString(amount); }

    /** Lấy một lệnh rút của organizer; không tồn tại hoặc không thuộc organizer thì 404. */
    @Override
    public PayoutResponse getOrganizerPayout(String organizerId, String payoutId) {
        Payout payout = payoutRepository.findById(payoutId).orElseThrow(() -> new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND));
        if (!organizerId.equals(payout.getOrganizerUserId())) throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND);
        return mapToResponse(payout);
    }

    /** Tìm lệnh rút của organizer theo khóa idempotency; không thấy hoặc không thuộc organizer thì 404. */
    @Override
    public PayoutResponse getByIdempotencyKey(String organizerId, String key) {
        Payout payout = payoutRepository.findByIdempotencyKey(key).orElseThrow(() -> new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND));
        if (!organizerId.equals(payout.getOrganizerUserId())) throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND);
        return mapToResponse(payout);
    }

    /** Organizer hủy lệnh rút; chỉ hủy được khi đang {@code PENDING}. */
    @Override
    @Transactional
    public PayoutResponse cancelPayout(String organizerId, String payoutId) {
        Payout payout = payoutRepository.findForUpdate(payoutId).orElseThrow(() -> new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND));
        if (!organizerId.equals(payout.getOrganizerUserId())) throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND);
        requireStatus(payout, PayoutStatus.PENDING);
        payout.setStatus(PayoutStatus.CANCELLED);
        return saveChange(payout);
    }

    /** Bắt đầu giải ngân: lệnh phải đang {@code APPROVED}, chuyển sang {@code PROCESSING} và ghi thời điểm xử lý. */
    @Override
    @Transactional
    public PayoutResponse startDisbursement(String payoutId) {
        Payout payout = payoutRepository.findForUpdate(payoutId).orElseThrow(() -> new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND));
        requireStatus(payout, PayoutStatus.APPROVED);
        requireReviewedAccount(payout);
        payout.setStatus(PayoutStatus.PROCESSING);
        payout.setProcessingAt(java.time.LocalDateTime.now());
        return saveChange(payout);
    }

    /**
     * Hoàn tất giải ngân: lệnh phải ở {@code APPROVED} hoặc {@code PROCESSING}; bắt buộc có mã tham chiếu và thời điểm
     * chuyển không nằm trong tương lai. Lưu tham chiếu, biên lai và chuyển sang {@code COMPLETED}.
     */
    @Override
    @Transactional
    public PayoutResponse completeDisbursement(String payoutId, String reference, java.time.LocalDateTime transferredAt, String receiptUrl) {
        Payout payout = payoutRepository.findForUpdate(payoutId).orElseThrow(() -> new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND));
        if (payout.getStatus() != PayoutStatus.APPROVED) requireStatus(payout, PayoutStatus.PROCESSING);
        if (reference == null || reference.isBlank() || transferredAt == null || transferredAt.isAfter(java.time.LocalDateTime.now()))
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST,
                    "Valid transfer reference and past transfer time are required");
        requireReviewedAccount(payout);
        payout.setTransferReference(reference);
        payout.setTransferReceiptUrl(receiptUrl);
        payout.setStatus(PayoutStatus.COMPLETED);
        payout.setTransferredAt(transferredAt);
        return saveChange(payout);
    }

    /** Admin duyệt lệnh rút đang {@code PENDING}, chuyển sang {@code APPROVED} và ghi thời điểm duyệt. */
    @Override
    @Transactional
    public PayoutResponse approvePayout(String payoutId) {
        Payout payout = payoutRepository.findForUpdate(payoutId)
                .orElseThrow(() -> new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.NOT_FOUND, "Payout not found with id: " + payoutId));
        requireStatus(payout, PayoutStatus.PENDING);
        requireReviewedAccount(payout);
        payout.setStatus(PayoutStatus.APPROVED);
        payout.setApprovedAt(java.time.LocalDateTime.now());
        return saveChange(payout);
    }

    /** Chuyển lệnh {@code PENDING} sang {@code DISPUTE}; bắt buộc có lý do, lý do được lưu làm thông báo công khai. */
    @Override
    @Transactional
    public PayoutResponse disputePayout(String payoutId, String reason) {
        Payout payout = payoutRepository.findForUpdate(payoutId)
                .orElseThrow(() -> new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.NOT_FOUND, "Payout not found with id: " + payoutId));
        requireStatus(payout, PayoutStatus.PENDING);
        if (reason == null || reason.isBlank()) throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.BAD_REQUEST, "Dispute reason is required");
        payout.setPublicReason(reason.trim());
        payout.setStatus(PayoutStatus.DISPUTE);
        return saveChange(payout);
    }

    /** Mở lại lệnh đang {@code DISPUTE}, đưa về {@code PENDING}. */
    @Override
    @Transactional
    public PayoutResponse reopenPayout(String payoutId) {
        Payout payout = payoutRepository.findForUpdate(payoutId)
                .orElseThrow(() -> new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.NOT_FOUND, "Payout not found with id: " + payoutId));
        requireStatus(payout, PayoutStatus.DISPUTE);
        payout.setStatus(PayoutStatus.PENDING);
        return saveChange(payout);
    }

    /** Từ chối lệnh {@code PENDING}, chuyển sang {@code REJECTED}; bắt buộc có lý do. */
    @Override
    @Transactional
    public PayoutResponse rejectPayout(String payoutId, String reason) {
        Payout payout = payoutRepository.findForUpdate(payoutId)
                .orElseThrow(() -> new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.NOT_FOUND, "Payout not found with id: " + payoutId));
        requireStatus(payout, PayoutStatus.PENDING);
        if (reason == null || reason.isBlank()) throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.BAD_REQUEST, "Rejection reason is required");
        payout.setPublicReason(reason.trim());
        payout.setStatus(PayoutStatus.REJECTED);
        return saveChange(payout);
    }

    private PayoutResponse saveChange(Payout payout) {
        Payout saved = payoutRepository.save(payout);
        enqueueChange(saved, saved.getStatus().name());
        return mapToResponse(saved);
    }

    private void enqueueChange(Payout payout, String status) {
        var payload = JsonNodeFactory.instance.objectNode()
                .put("changeId", java.util.UUID.randomUUID().toString())
                .put("payoutId", payout.getId())
                .put("organizerId", payout.getOrganizerUserId())
                .put("amount", requestedAmount(payout))
                .put("status", status);
        outboxEventRepository.save(OutboxEvent.builder().aggregateType("PAYOUT").aggregateId(payout.getId())
                .eventType("PAYOUT_" + status).topic("haloticket.payout.lifecycle.v1").payload(payload.toString()).build());
    }

    @Override
    @Transactional
    public PayoutTransferQr transferQr(String payoutId) {
        Payout payout = payoutRepository.findForUpdate(payoutId).orElseThrow(() ->
                new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND));
        if (payout.getStatus() != PayoutStatus.APPROVED) requireStatus(payout, PayoutStatus.PROCESSING);
        requireReviewedAccount(payout);
        return PayoutTransferQr.generate(payout, requestedAmount(payout));
    }

    /** Liệt kê các lệnh rút đang {@code PENDING}. */
    @Override
    public List<PayoutResponse> getPendingPayouts() {
        return payoutRepository.findByStatus(PayoutStatus.PENDING)
                .stream().map(this::mapToResponse).collect(Collectors.toList());
    }

    /** Gắn nhãn từ dữ liệu mà admin có quyền xem, bao gồm sự kiện riêng tư và đã kết thúc. */
    @Override
    public List<PayoutResponse> getAllAdminPayouts(String authorization) {
        List<Payout> payouts = payoutRepository.findAll();
        List<String> eventIds = payouts.stream().map(Payout::getEventId)
                .filter(id -> id != null && !id.isBlank()).distinct().toList();
        Map<String, List<PayoutEventMetadata>> events = new HashMap<>();
        int batchSize = 500;
        for (int start = 0; start < eventIds.size(); start += batchSize) {
            var ids = new HashSet<>(eventIds.subList(start, Math.min(start + batchSize, eventIds.size())));
            for (PayoutEventMetadata event : readPayoutMetadata(authorization, ids)) {
                events.computeIfAbsent(event.id(), ignored -> new ArrayList<>()).add(event);
            }
        }
        return payouts.stream().map(payout -> mapAdminResponse(payout, events.getOrDefault(payout.getEventId(), List.of()))).toList();
    }

    @Override
    public PayoutResponse getAdminPayout(String payoutId, String authorization) {
        Payout payout = payoutRepository.findById(payoutId).orElseThrow(() ->
                new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND));
        String eventId = payout.getEventId();
        List<PayoutEventMetadata> matches = eventId == null || eventId.isBlank() ? List.of() :
                readPayoutMetadata(authorization, Set.of(eventId)).stream()
                        .filter(candidate -> eventId.equals(candidate.id())).toList();
        return mapAdminResponse(payout, matches);
    }

    private List<PayoutEventMetadata> readPayoutMetadata(String authorization, Set<String> eventIds) {
        try {
            return eventServiceClient.getPayoutMetadata(authorization, eventIds);
        } catch (feign.FeignException ignored) {
            // Metadata không được làm gián đoạn hàng đợi chi trả.
            return List.of();
        }
    }

    private PayoutResponse mapAdminResponse(Payout payout, List<PayoutEventMetadata> matches) {
        PayoutResponse response = mapToResponse(payout);
        response.setNetAmount((double) requestedAmount(payout));
        if (matches.isEmpty()) return response;
        response.setEventName(matches.getFirst().title());
        if (payout.getOrganizerUserId() != null) {
            List<String> names = matches.stream()
                    .filter(candidate -> payout.getOrganizerUserId().equals(candidate.organizerUserId()))
                    .map(PayoutEventMetadata::organizerName).filter(name -> name != null && !name.isBlank())
                    .distinct().limit(2).toList();
            if (names.size() == 1) response.setOrganizerName(names.getFirst());
        }
        return response;
    }

    /** Liệt kê các lệnh rút của một organizer. */
    @Override
    public List<PayoutResponse> getOrganizerPayouts(String organizerId) {
        return payoutRepository.findByOrganizerUserId(organizerId)
                .stream().map(this::mapToResponse).collect(Collectors.toList());
    }

    /** Chuyển entity {@code Payout} sang DTO, che số tài khoản, thêm cờ {@code canCancel} và dòng thời gian. */
    private PayoutResponse mapToResponse(Payout p) {
        return PayoutResponse.builder()
                .id(p.getId())
                .eventId(p.getEventId())
                .organizerUserId(p.getOrganizerUserId())
                .grossAmount(p.getGrossAmount())
                .platformFee(p.getPlatformFee())
                .netAmount(p.getNetAmount())
                .status(p.getStatus())
                .transferredAt(p.getTransferredAt())
                .approvedAt(p.getApprovedAt())
                .processingAt(p.getProcessingAt())
                .advanceRateSnapshot(p.getAdvanceRateSnapshot()).policyVersionSnapshot(p.getPolicyVersionSnapshot())
                .policyScopeSnapshot(p.getPolicyScopeSnapshot())
                .availableAmountSnapshot(asString(p.getAvailableAmountSnapshot())).advanceBaseSnapshot(asString(p.getAdvanceBaseSnapshot()))
                .advanceLimitSnapshot(asString(p.getAdvanceLimitSnapshot())).paidAmountSnapshot(asString(p.getPaidAmountSnapshot()))
                .reservedAmountSnapshot(asString(p.getReservedAmountSnapshot()))
                .createdAt(p.getCreatedAt())
                .updatedAt(p.getUpdatedAt())
                .requestType(p.getRequestType() == null || p.getRequestType().isBlank() ? "LEGACY" : p.getRequestType())
                .requestedAmount(Long.toString(requestedAmount(p)))
                .transferReference(p.getTransferReference())
                .accountHolderSnapshot(p.getAccountHolderSnapshot())
                .maskedAccountNumber(mask(p.getAccountNumberSnapshot()))
                .bankNameSnapshot(p.getBankNameSnapshot())
                .accountSnapshot(p.getBankNameSnapshot() == null && p.getAccountHolderSnapshot() == null && p.getAccountNumberSnapshot() == null
                        ? null : PayoutResponse.AccountSnapshot.builder().bankName(p.getBankNameSnapshot())
                        .accountHolder(p.getAccountHolderSnapshot()).accountNumberMasked(mask(p.getAccountNumberSnapshot())).build())
                .canCancel(p.getStatus() == PayoutStatus.PENDING)
                .publicReason(p.getPublicReason())
                .quoteId(p.getQuoteId())
                .receiptUrl(p.getTransferReceiptUrl())
                .timeline(timeline(p))
                .build();
    }

    /** Dựng dòng thời gian trạng thái của lệnh rút từ các mốc thời gian đã có. */
    private List<PayoutResponse.TimelineEntry> timeline(Payout payout) {
        List<PayoutResponse.TimelineEntry> entries = new ArrayList<>();
        if (payout.getCreatedAt() != null) entries.add(timelineEntry("PENDING", payout.getCreatedAt(), null));
        if (payout.getApprovedAt() != null) entries.add(timelineEntry("APPROVED", payout.getApprovedAt(), null));
        if (payout.getProcessingAt() != null) entries.add(timelineEntry("PROCESSING", payout.getProcessingAt(), null));
        if (payout.getStatus() == PayoutStatus.REJECTED || payout.getStatus() == PayoutStatus.DISPUTE || payout.getStatus() == PayoutStatus.CANCELLED)
            entries.add(timelineEntry(payout.getStatus().name(), payout.getUpdatedAt(), payout.getPublicReason()));
        if (payout.getTransferredAt() != null) entries.add(timelineEntry("COMPLETED", payout.getTransferredAt(), null));
        boolean represented = entries.stream().anyMatch(entry -> entry.getStatus().equals(payout.getStatus().name()));
        if (!represented && payout.getStatus() != PayoutStatus.PENDING && payout.getUpdatedAt() != null)
            entries.add(timelineEntry(payout.getStatus().name(), payout.getUpdatedAt(), payout.getPublicReason()));
        return entries;
    }

    /** Tạo một mục trong dòng thời gian trạng thái. */
    private PayoutResponse.TimelineEntry timelineEntry(String status, LocalDateTime at, String reason) {
        return PayoutResponse.TimelineEntry.builder().status(status).at(at).reason(reason)
                .occurredAt(at).publicMessage(reason).build();
    }

    /** Kiểm tra tài khoản đã xác minh dưới khóa ghi trước khi duyệt hoặc chi trả. */
    private void requireReviewedAccount(Payout payout) {
        accountRepository.findForUpdate(payout.getOrganizerUserId())
                .filter(account -> account.matchesRequest(payout) && account.hasBankVerification())
                .orElseThrow(() -> new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.CONFLICT, "Payout account changed or requires bank verification"));
    }

    private void requireStatus(Payout payout, PayoutStatus expected) {
        if (payout.getStatus() != expected) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.CONFLICT,
                    "Payout status changed; reload and review the request");
        }
    }
}
