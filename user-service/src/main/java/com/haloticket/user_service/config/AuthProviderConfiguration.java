package com.haloticket.user_service.config;

import com.haloticket.user_service.service.impl.KeycloakAuthAdapter;
import com.haloticket.user_service.repository.AuthOtpChallengeRepository;
import com.haloticket.user_service.service.AuthApplicationService.AuthException;
import com.haloticket.user_service.service.AuthResponses;
import com.haloticket.user_service.service.KeycloakAuthPort;
import com.haloticket.user_service.service.OtpDeliveryPort;
import com.haloticket.user_service.repository.UserRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

/** Cấu hình các cổng xác thực: gửi OTP và Keycloak, kèm bản dự phòng báo lỗi 503 khi nhà cung cấp chưa sẵn sàng. */
@Configuration
@EnableConfigurationProperties(KeycloakProperties.class)
public class AuthProviderConfiguration {

    /** Cổng gửi OTP mặc định, chỉ dùng khi chưa có bean khác: luôn báo lỗi 503 {@code OTP_DELIVERY_UNAVAILABLE}. */
    @Bean
    @ConditionalOnMissingBean(OtpDeliveryPort.class)
    OtpDeliveryPort otpDeliveryPort() {
        return (email, purpose, otp, expiresAt) -> {
            throw new AuthException("OTP_DELIVERY_UNAVAILABLE", "Verification email delivery is unavailable", 503);
        };
    }

    /**
     * Bộ chuyển đổi gọi Keycloak thật, bật khi {@code keycloak.enabled} là true hoặc không khai báo.
     *
     * @param properties cấu hình Keycloak
     * @param userRepository kho người dùng
     * @param challengeRepository kho thử thách OTP
     */
    @Bean
    @ConditionalOnProperty(name = "keycloak.enabled", havingValue = "true", matchIfMissing = true)
    KeycloakAuthPort keycloakAuthAdapter(
            KeycloakProperties properties,
            UserRepository userRepository,
            AuthOtpChallengeRepository challengeRepository
    ) {
        RestClient restClient = RestClient.builder().build();
        return new KeycloakAuthAdapter(properties, restClient, userRepository, challengeRepository);
    }

    /** Cổng Keycloak dự phòng khi không có bean thật: mọi thao tác đều báo lỗi 503 {@code KEYCLOAK_UNAVAILABLE}. */
    @Bean
    @ConditionalOnMissingBean(KeycloakAuthPort.class)
    KeycloakAuthPort fallbackKeycloakAuthPort() {
        return new KeycloakAuthPort() {
            public void ensureRegistrationAvailable(String email) { throw unavailable(); }
            public void register(String email, String password) { throw unavailable(); }
            public void registerDormant(String email) { throw unavailable(); }
            public void setAdminRole(String userId, boolean granted) { throw unavailable(); }
            public void revokeSessions(String userId) { throw unavailable(); }
            public AccountSecurity accountSecurity(String subject, String current) { throw unavailable(); }
            public void verifyCurrentPassword(String subject, String email, String password, String otp) { throw unavailable(); }
            public void revokeOtherSessions(String subject, String current, String requested) { throw unavailable(); }
            public java.util.Optional<String> resolvePasswordResetEmail(String identifier) { throw unavailable(); }
            public String issueResetToken(String challengeId) { throw unavailable(); }
            public void resetPassword(String resetToken, String password) { throw unavailable(); }
            public void changePassword(String keycloakUserId, String newPassword) { throw unavailable(); }
            public AuthResponses.Login login(String email, String password) { throw unavailable(); }
            public AuthResponses.Login refresh(String refreshToken, String clientId) { throw unavailable(); }
            private AuthException unavailable() {
                return new AuthException("KEYCLOAK_UNAVAILABLE", "Identity provider is unavailable", 503);
            }
        };
    }
}
