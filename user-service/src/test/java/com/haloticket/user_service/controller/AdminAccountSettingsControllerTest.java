package com.haloticket.user_service.controller;

import com.haloticket.user_service.dto.response.EkycStatusResponse;
import com.haloticket.user_service.entity.User;
import com.haloticket.user_service.enums.EkycVerificationStatus;
import com.haloticket.user_service.enums.Role;
import com.haloticket.user_service.enums.UserStatus;
import com.haloticket.user_service.repository.UserRepository;
import com.haloticket.user_service.service.EkycService;
import com.haloticket.user_service.service.KeycloakAuthPort;
import com.haloticket.user_service.service.AdminSessionClients;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.ResponseStatusException;

import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class AdminAccountSettingsControllerTest {
    private final UserRepository users = mock(UserRepository.class);
    private final KeycloakAuthPort keycloak = mock(KeycloakAuthPort.class);
    private final EkycService ekyc = mock(EkycService.class);
    private final AdminSessionClients sessionClients = mock(AdminSessionClients.class);
    private final AdminAccountSettingsController controller = new AdminAccountSettingsController(users, keycloak, ekyc, sessionClients);
    private final User user = User.builder().keycloakId("admin-1").roles(Set.of(Role.ADMIN)).status(UserStatus.ACTIVE).build();

    @BeforeEach
    void setUp() {
        when(users.findByKeycloakId("admin-1")).thenReturn(Optional.of(user));
    }

    @Test
    void managedAccountRequiresSetupAndApprovedIdentity() {
        user.setAdminSetupRequired(true);
        assertThat(controller.access(jwt(false), null).getBody().state()).isEqualTo("SETUP_REQUIRED");
        verifyNoInteractions(ekyc);

        for (var status : Set.of(EkycVerificationStatus.PENDING, EkycVerificationStatus.REJECTED, EkycVerificationStatus.EXPIRED)) {
            when(ekyc.getStatus("admin-1")).thenReturn(new EkycStatusResponse(status, null, null, null, null, null));
            assertThat(controller.access(jwt(true), null).getBody().state()).isEqualTo("VERIFICATION_REQUIRED");
        }
        when(ekyc.getStatus("admin-1")).thenReturn(new EkycStatusResponse(EkycVerificationStatus.APPROVED, null, null, null, null, null));
        assertThat(controller.access(jwt(true), "browser-agent").getBody().state()).isEqualTo("ACTIVE");
        verify(sessionClients).observe("admin-1", "current", "browser-agent");
    }

    @Test
    void staleAdminTokenCannotRestoreAccessAfterSuspensionOrRoleRemoval() {
        user.setStatus(UserStatus.BANNED);
        assertThat(controller.access(jwt(true), null).getBody().state()).isEqualTo("SUSPENDED");
        assertThatThrownBy(() -> controller.security(jwt(true), null)).isInstanceOf(ResponseStatusException.class);
        user.setStatus(UserStatus.ACTIVE);
        user.setRoles(Set.of(Role.CUSTOMER));
        assertThat(controller.access(jwt(true), null).getBody().state()).isEqualTo("DENIED");
        verifyNoInteractions(keycloak);
    }

    @Test
    void returnsMaskedIdentityAndPreservesCurrentSession() {
        when(ekyc.getStatus("admin-1")).thenReturn(new EkycStatusResponse(EkycVerificationStatus.APPROVED, "Admin", "010203040506", null, null, null));
        assertThat(controller.identity(jwt(true)).getBody().documentNumber()).isEqualTo("•••• 0506");
        assertThatThrownBy(() -> controller.revokeOtherSessions(jwt(true), "current")).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(keycloak);
        controller.revokeOtherSessions(jwt(true), "other");
        verify(keycloak).revokeOtherSessions("admin-1", "current", "other");
    }

    @Test
    void savesToastPreferencesOnlyForTheAuthenticatedAdministrator() {
        var topics = Set.of(AdminAccountSettingsController.Topic.FINANCE);
        var update = new AdminAccountSettingsController.PreferenceUpdate(false, topics);
        assertThat(controller.notifications(jwt(true)).getBody().showToasts()).isTrue();
        when(users.updateAdminToastPreferences("admin-1", UserStatus.ACTIVE, Role.ADMIN, false, "FINANCE")).thenReturn(1);
        assertThat(controller.notifications(jwt(true), update).getBody())
                .isEqualTo(new AdminAccountSettingsController.Preferences(false, topics));
        user.setAdminShowToasts(false);
        user.setAdminMutedToastTopics("FINANCE");
        assertThat(controller.notifications(jwt(true)).getBody())
                .isEqualTo(new AdminAccountSettingsController.Preferences(false, topics));
        assertThat(controller.toastPolicy(jwt(true), "PAYMENT_FAILED", "FINANCE", "").getBody().visible()).isFalse();
        assertThat(controller.toastPolicy(jwt(true), "PAYMENT_FAILED", "FINANCE", "URGENT").getBody().visible()).isTrue();
        assertThat(controller.toastPolicy(jwt(true), "ACCOUNT_PASSWORD_CHANGED", "", "").getBody().visible()).isTrue();
    }

    @Test
    void joinsOnlyLiveProviderSessionsWithObservedBrowserData() {
        var active = new KeycloakAuthPort.SessionDetails("current", "172.18.0.…", null, null, true, java.util.List.of("haloticket-web"));
        when(keycloak.accountSecurity("admin-1", "current")).thenReturn(
                new KeycloakAuthPort.AccountSecurity(true, true, java.util.List.of(active), java.time.Instant.EPOCH));
        when(sessionClients.forSubject("admin-1")).thenReturn(java.util.Map.of(
                "current", new AdminSessionClients.Client("Windows", "Edge 120"),
                "expired", new AdminSessionClients.Client("Android", "Chrome 120")));
        when(sessionClients.endedSessions("admin-1", java.util.List.of(active))).thenReturn(java.util.List.of(
                new AdminSessionClients.SessionSnapshot("ended", null, java.time.Instant.EPOCH, java.time.Instant.EPOCH,
                        java.util.List.of("haloticket-web"), null, null)));
        var response = controller.security(jwt(true), "browser-agent").getBody();
        assertThat(response.otpActivatedAt()).isEqualTo(java.time.Instant.EPOCH);
        assertThat(response.sessions()).hasSize(2);
        assertThat(response.sessions().getFirst()).satisfies(session -> {
            assertThat(session.id()).isEqualTo("current");
            assertThat(session.device()).isEqualTo("Windows");
            assertThat(session.browser()).isEqualTo("Edge 120");
            assertThat(session.active()).isTrue();
        });
        assertThat(response.sessions().getLast().id()).isEqualTo("ended");
        assertThat(response.sessions().getLast().active()).isFalse();
    }

    private Jwt jwt(boolean verified) {
        return Jwt.withTokenValue("test").header("alg", "none").subject("admin-1")
                .claim("email_verified", verified).claim("sid", "current").build();
    }
}
