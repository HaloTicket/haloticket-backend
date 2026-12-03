package com.haloticket.user_service.controller;

import com.haloticket.user_service.enums.Role;
import com.haloticket.user_service.enums.UserStatus;
import com.haloticket.user_service.enums.EkycVerificationStatus;
import com.haloticket.user_service.repository.UserRepository;
import com.haloticket.user_service.service.EkycService;
import com.haloticket.user_service.entity.User;
import com.haloticket.user_service.dto.response.EkycStatusResponse;
import com.haloticket.user_service.service.KeycloakAuthPort;
import com.haloticket.user_service.service.AdminSessionClients;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/** Cài đặt thuộc về quản trị viên đang đăng nhập; các bản ghi hộp thư dùng chung được giữ nguyên. */
@RestController
@RequestMapping("/api/users/me/admin-settings")
@PreAuthorize("hasRole('ADMIN')")
@RequiredArgsConstructor
public class AdminAccountSettingsController {
    public enum Topic { MODERATION, FINANCE, TRANSFERS, ACCOUNTS, COMPLAINTS }
    public record Preferences(boolean showToasts, Set<Topic> mutedTopics) {}
    public record PreferenceUpdate(Boolean showToasts, Set<Topic> mutedTopics) {}
    public record Access(String state) {}
    public record ToastPolicy(boolean visible) {}
    public record BrowserSession(String id, String address, java.time.Instant startedAt, java.time.Instant lastAccess,
                                 boolean current, boolean active, List<String> clients, String device, String browser) {}
    public record BrowserSecurity(boolean otpConfigured, boolean currentSessionKnown, List<BrowserSession> sessions, java.time.Instant otpActivatedAt) {}

    private final UserRepository users;
    private final KeycloakAuthPort keycloak;
    private final EkycService ekyc;
    private final AdminSessionClients sessionClients;

    @GetMapping("/access")
    public ResponseEntity<Access> access(@AuthenticationPrincipal Jwt jwt,
                                         @RequestHeader(value = HttpHeaders.USER_AGENT, required = false) String userAgent) {
        var user = users.findByKeycloakId(jwt.getSubject()).orElse(null);
        String state = accessState(user, jwt);
        if ("ACTIVE".equals(state)) sessionClients.observe(jwt.getSubject(), currentSession(jwt), userAgent);
        return privateResponse(new Access(state));
    }

    private String accessState(User user, Jwt jwt) {
        if (user == null || user.getRoles() == null || !user.getRoles().contains(Role.ADMIN)) return "DENIED";
        if (user.getStatus() != UserStatus.ACTIVE) return user.getStatus() == UserStatus.BANNED ? "SUSPENDED" : "INACTIVE";
        if (Boolean.TRUE.equals(user.getAdminSetupRequired())) {
            if (!Boolean.TRUE.equals(jwt.getClaimAsBoolean("email_verified"))) return "SETUP_REQUIRED";
            if (ekyc.getStatus(user.getKeycloakId()).status() != EkycVerificationStatus.APPROVED)
                return "VERIFICATION_REQUIRED";
        }
        return "ACTIVE";
    }

    @GetMapping("/notifications")
    public ResponseEntity<Preferences> notifications(@AuthenticationPrincipal Jwt jwt) {
        return privateResponse(preferences(activeAdmin(jwt)));
    }

    private Preferences preferences(User user) {
        String topics = user.getAdminMutedToastTopics();
        Set<Topic> muted = topics == null || topics.isBlank() ? Set.of() :
                List.of(topics.split(",")).stream().map(Topic::valueOf).collect(Collectors.toUnmodifiableSet());
        return new Preferences(!Boolean.FALSE.equals(user.getAdminShowToasts()), muted);
    }

    @GetMapping("/notifications/toast-policy")
    public ResponseEntity<ToastPolicy> toastPolicy(@AuthenticationPrincipal Jwt jwt, @RequestParam(defaultValue = "") String type,
                                                   @RequestParam(defaultValue = "") String category,
                                                   @RequestParam(defaultValue = "") String priority) {
        var user = activeAdmin(jwt);
        String normalized = type.toUpperCase(Locale.ROOT);
        if ("URGENT".equals(priority) || normalized.matches("(SYSTEM|SECURITY|AUTH|LOGIN)_.*")
                || normalized.matches("(^|.*_)(SECURITY|PASSWORD|CREDENTIAL|LOGIN|OTP|TOTP|2FA)(_|$).*")) {
            return privateResponse(new ToastPolicy(true));
        }
        Topic topic = toastTopic(normalized, category);
        var preferences = preferences(user);
        return privateResponse(new ToastPolicy(topic == null || (preferences.showToasts() && !preferences.mutedTopics().contains(topic))));
    }

    private Topic toastTopic(String type, String category) {
        if (type.matches("(INTERACTION_REPORT|REPORT|COMPLAINT|DISPUTE)_.*")) return Topic.COMPLAINTS;
        if (type.matches("(RESALE|GIFT|TICKET_TRANSFER|MARKETPLACE)_.*")) return Topic.TRANSFERS;
        if (type.matches("(EKYC|USER|ACCOUNT|ORGANIZER)_.*")) return Topic.ACCOUNTS;
        if ("FINANCE".equals(category) || type.matches("(PAYMENT|PAYOUT|REFUND|RECONCILIATION|BOOKING|STOCK|FINANCE|ORDER|SETTLEMENT|WALLET|INVOICE)_.*")) return Topic.FINANCE;
        if (Set.of("BLOG", "EVENT", "INTERACTION").contains(category)
                || type.matches("(EVENT|BLOG|INTERACTION|REVIEW|COMMENT)_.*")) return Topic.MODERATION;
        return null;
    }

    @GetMapping("/identity")
    public ResponseEntity<EkycStatusResponse> identity(@AuthenticationPrincipal Jwt jwt) {
        var user = admin(jwt);
        var status = ekyc.getStatus(user.getKeycloakId());
        String document = status.documentNumber();
        String masked = document == null || document.isBlank() ? null
                : "••••" + (document.length() > 4 ? " " + document.substring(document.length() - 4) : "");
        return privateResponse(new EkycStatusResponse(status.status(), status.legalName(), masked, status.verifiedAt(),
                status.identityVersion(), status.reasonCode(), status.birthDate(), status.address(), status.documentExpiresOn()));
    }

    @PutMapping("/notifications")
    public ResponseEntity<Preferences> notifications(@AuthenticationPrincipal Jwt jwt, @RequestBody PreferenceUpdate request) {
        var user = activeAdmin(jwt);
        if (request.showToasts() == null || request.mutedTopics() == null || request.mutedTopics().stream().anyMatch(java.util.Objects::isNull)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_NOTIFICATION_PREFERENCES");
        }
        String topics = request.mutedTopics().stream().map(Topic::name).sorted().collect(Collectors.joining(","));
        if (users.updateAdminToastPreferences(user.getKeycloakId(), UserStatus.ACTIVE, Role.ADMIN, request.showToasts(), topics) != 1)
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return privateResponse(new Preferences(request.showToasts(), request.mutedTopics()));
    }

    @GetMapping("/security")
    public ResponseEntity<BrowserSecurity> security(@AuthenticationPrincipal Jwt jwt,
                                                     @RequestHeader(value = HttpHeaders.USER_AGENT, required = false) String userAgent) {
        var user = admin(jwt);
        String subject = user.getKeycloakId();
        String current = currentSession(jwt);
        var security = keycloak.accountSecurity(subject, current);
        if (security.currentSessionKnown()) sessionClients.observe(subject, current, userAgent);
        var clients = sessionClients.forSubject(subject);
        var browserSessions = new java.util.ArrayList<BrowserSession>();
        security.sessions().forEach(session -> {
            var client = clients.get(session.id());
            browserSessions.add(new BrowserSession(session.id(), session.address(), session.startedAt(), session.lastAccess(), session.current(),
                    true, session.clients(), client == null ? null : client.device(), client == null ? null : client.browser()));
        });
        sessionClients.endedSessions(subject, security.sessions()).forEach(session -> browserSessions.add(new BrowserSession(
                session.id(), session.address(), session.startedAt(), session.lastAccess(), false, false,
                session.applications(), session.device(), session.browser())));
        return privateResponse(new BrowserSecurity(security.otpConfigured(), security.currentSessionKnown(), browserSessions, security.otpActivatedAt()));
    }

    @DeleteMapping("/sessions")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revokeOtherSessions(@AuthenticationPrincipal Jwt jwt, @RequestParam(required = false) String id) {
        var user = admin(jwt);
        String current = currentSession(jwt);
        if (current == null || current.isBlank() || current.equals(id)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "CURRENT_SESSION_REQUIRED");
        }
        keycloak.revokeOtherSessions(user.getKeycloakId(), current, id);
    }

    private String currentSession(Jwt jwt) {
        String session = jwt.getClaimAsString("sid");
        return session == null ? jwt.getClaimAsString("session_state") : session;
    }

    private User admin(Jwt jwt) {
        if (jwt == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        return users.findByKeycloakId(jwt.getSubject()).filter(user -> user.getStatus() == UserStatus.ACTIVE
                        && user.getRoles() != null && user.getRoles().contains(Role.ADMIN))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
    }

    private User activeAdmin(Jwt jwt) {
        var user = admin(jwt);
        if (!"ACTIVE".equals(accessState(user, jwt))) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return user;
    }

    private static <T> ResponseEntity<T> privateResponse(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value);
    }
}
