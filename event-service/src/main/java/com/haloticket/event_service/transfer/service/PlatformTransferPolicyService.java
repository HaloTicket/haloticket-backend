package com.haloticket.event_service.transfer.service;

import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.event.service.EventNotificationSupport;
import com.haloticket.event_service.member.model.StaffAssignmentStatus;
import com.haloticket.event_service.member.model.StaffRole;
import com.haloticket.event_service.member.repository.StaffAssignmentRepository;
import com.haloticket.event_service.organizer.service.OrganizerOperationalStatus;
import com.haloticket.event_service.shared.authz.EventAccessService;
import com.haloticket.event_service.transfer.dto.PlatformTransferPolicyResponse;
import com.haloticket.event_service.transfer.dto.PlatformTransferPolicyResponse.Impact;
import com.haloticket.event_service.transfer.dto.PlatformTransferPolicyResponse.Update;
import com.haloticket.event_service.transfer.entity.PlatformTransferPolicy;
import com.haloticket.event_service.transfer.repository.PlatformTransferPolicyRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static com.haloticket.event_service.transfer.entity.PlatformTransferPolicy.MAX_FEE;
import static com.haloticket.event_service.transfer.entity.PlatformTransferPolicy.MAX_RES;
import static com.haloticket.event_service.transfer.entity.PlatformTransferPolicy.SINGLETON_ID;
import static com.haloticket.event_service.transfer.service.TransferPolicySupport.PLATFORM_SCOPE;

@Service
@RequiredArgsConstructor
public class PlatformTransferPolicyService {
    private final PlatformTransferPolicyRepository repository;
    private final TransferPolicySupport support;
    private final EventAccessService access;
    private final EventRepository events;
    private final StaffAssignmentRepository assignments;
    private final EventNotificationSupport notifications;

    @Transactional(readOnly = true)
    public PlatformTransferPolicyResponse get() {
        return PlatformTransferPolicyResponse.from(current(), EventAccessService.isPlatformAdmin());
    }

    @Transactional(readOnly = true)
    public Impact impact(Update request) {
        access.requirePlatformAdmin();
        validate(request);
        support.version(request.expectedVersion(), version(current()));
        Set<String> resaleEvents = repository.findAffectedResaleEvents(request.resaleEnabled(), request.minResalePercent(),
                request.maxResalePercent(), request.maxServiceFeePercent());
        Set<String> giftEvents = repository.findAffectedGiftEvents(request.giftEnabled(), request.requireGiftEkyc(),
                request.maxGiftCount());
        Set<String> all = new HashSet<>(resaleEvents);
        all.addAll(giftEvents);
        return new Impact(all.size(), resaleEvents, giftEvents);
    }

    @Transactional
    public PlatformTransferPolicyResponse update(Update request, String authorization) {
        access.requirePlatformAdmin();
        String actor = access.actor(authorization);
        validate(request);
        repository.initialize(MAX_RES, MAX_FEE);
        PlatformTransferPolicy policy = repository.lockCurrent();
        support.version(request.expectedVersion(), version(policy));
        var before = PlatformTransferPolicyResponse.from(policy, true);
        policy.setResaleEnabled(request.resaleEnabled());
        policy.setMinResalePercent(request.minResalePercent());
        policy.setMaxResalePercent(request.maxResalePercent());
        policy.setMaxServiceFeePercent(request.maxServiceFeePercent());
        policy.setGiftEnabled(request.giftEnabled());
        policy.setRequireGiftEkyc(request.requireGiftEkyc());
        policy.setMaxGiftCount(request.maxGiftCount());
        policy.setUpdatedAt(Instant.now());
        policy.setUpdatedBy(actor);
        var after = PlatformTransferPolicyResponse.from(repository.saveAndFlush(policy), true);
        support.audit(PLATFORM_SCOPE, PLATFORM_SCOPE, actor, before, after, after.version());
        publishChanges(before, after);
        return after;
    }

    @Transactional(readOnly = true)
    public void requireResaleAllowed(boolean enabled, BigDecimal min, BigDecimal max, BigDecimal fee, boolean unchanged) {
        if (!enabled && unchanged) return;
        PlatformTransferPolicy policy = current();
        if ((enabled && !policy.isResaleEnabled()) || min.compareTo(policy.getMinResalePercent()) < 0
                || max.compareTo(policy.getMaxResalePercent()) > 0 || fee.compareTo(policy.getMaxServiceFeePercent()) > 0) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "PLATFORM_RESALE_POLICY_VIOLATION");
        }
    }

    @Transactional(readOnly = true)
    public void requireGiftAllowed(boolean enabled, boolean requireEkyc, int maxGiftCount, boolean unchanged) {
        if (!enabled && unchanged) return;
        PlatformTransferPolicy policy = current();
        if ((enabled && !policy.isGiftEnabled()) || (policy.isRequireGiftEkyc() && !requireEkyc)
                || (policy.getMaxGiftCount() > 0 && (maxGiftCount == 0 || maxGiftCount > policy.getMaxGiftCount()))) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "PLATFORM_GIFT_POLICY_VIOLATION");
        }
    }

    private PlatformTransferPolicy current() {
        return repository.findById(SINGLETON_ID).orElseGet(PlatformTransferPolicy::new);
    }

    private static long version(PlatformTransferPolicy policy) {
        return policy.getVersion() == null ? 0 : policy.getVersion();
    }

    private static void validate(Update request) {
        if (request.resaleEnabled() == null || request.giftEnabled() == null || request.requireGiftEkyc() == null
                || !validPercent(request.minResalePercent(), MAX_RES) || !validPercent(request.maxResalePercent(), MAX_RES)
                || request.minResalePercent().compareTo(request.maxResalePercent()) > 0
                || !validPercent(request.maxServiceFeePercent(), MAX_FEE)
                || request.maxGiftCount() == null || request.maxGiftCount() < 0 || request.maxGiftCount() > 100) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_PLATFORM_POLICY");
        }
    }

    private static boolean validPercent(BigDecimal value, BigDecimal upper) {
        return value != null && value.signum() >= 0 && value.compareTo(upper) <= 0 && value.stripTrailingZeros().scale() <= 3;
    }

    private void publishChanges(PlatformTransferPolicyResponse before, PlatformTransferPolicyResponse after) {
        Set<String> affected = new HashSet<>();
        if (before.resaleEnabled() != after.resaleEnabled()
                || before.minResalePercent().compareTo(after.minResalePercent()) != 0
                || before.maxResalePercent().compareTo(after.maxResalePercent()) != 0
                || before.maxServiceFeePercent().compareTo(after.maxServiceFeePercent()) != 0) {
            Set<String> resaleBefore = repository.findAffectedResaleEvents(before.resaleEnabled(),
                    before.minResalePercent(), before.maxResalePercent(), before.maxServiceFeePercent());
            Set<String> resaleAfter = repository.findAffectedResaleEvents(after.resaleEnabled(),
                    after.minResalePercent(), after.maxResalePercent(), after.maxServiceFeePercent());
            support.publishPlatformResaleChange(before, after, resaleBefore, resaleAfter);
            affected.addAll(resaleAfter);
            affected.removeAll(resaleBefore);
        }
        if (before.giftEnabled() != after.giftEnabled() || before.requireGiftEkyc() != after.requireGiftEkyc()
                || before.maxGiftCount() != after.maxGiftCount()) {
            var newGiftBlocks = new HashSet<>(repository.findAffectedGiftEvents(after.giftEnabled(),
                    after.requireGiftEkyc(), after.maxGiftCount()));
            newGiftBlocks.removeAll(repository.findAffectedGiftEvents(before.giftEnabled(),
                    before.requireGiftEkyc(), before.maxGiftCount()));
            affected.addAll(newGiftBlocks);
        }
        notifyAffectedOrganizers(affected, after.version());
    }

    private void notifyAffectedOrganizers(Set<String> affected, long version) {
        if (affected.isEmpty()) return;

        for (var event : events.findAllById(affected)) {
            Set<String> recipients = new HashSet<>();
            var organizer = OrganizerOperationalStatus.primaryOrganizer(event);
            if (organizer != null && organizer.getUserId() != null) recipients.add(organizer.getUserId());
            assignments.findByEventId(event.getId()).stream()
                    .filter(assignment -> assignment.getRole() == StaffRole.OWNER && assignment.getStatus() == StaffAssignmentStatus.ACTIVE)
                    .map(assignment -> assignment.getUserId()).filter(userId -> userId != null && !userId.isBlank())
                    .forEach(recipients::add);
            String url = "/organizer/events/" + event.getId() + "/manage/transfers";
            Map<String, Object> variables = Map.of("eventId", event.getId(), "link", url, "targetUrl", url,
                    "deepLink", url, "policyVersion", version);
            for (String recipient : recipients) {
                notifications.publish(recipient, "EVENT_TRANSFER_POLICY_CHANGED", "Chính sách chuyển nhượng vé đã thay đổi",
                        "Kiểm tra và cập nhật cấu hình chuyển nhượng của sự kiện " + event.getTitle() + ".", variables);
            }
        }
    }
}
