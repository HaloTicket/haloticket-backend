package com.haloticket.user_service.controller;

import com.haloticket.user_service.entity.User;
import com.haloticket.user_service.enums.Role;
import com.haloticket.user_service.enums.UserStatus;
import com.haloticket.user_service.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.Set;
import java.util.UUID;

import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "auth.otp.pepper=test-only-otp-pepper",
        "authz.event-scope.internal-token=test-internal-secret",
        "spring.datasource.url=jdbc:h2:mem:notif_recipient_test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "eureka.client.enabled=false",
        "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://issuer.example",
        "spring.security.oauth2.resourceserver.jwt.jwk-set-uri=https://issuer.example/jwks"
})
@AutoConfigureMockMvc
class NotificationRecipientControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UserRepository userRepository;

    @Test
    @Transactional
    void adminsEndpointEnforcesInternalTokenAndReturnsOnlyActiveAdmins() throws Exception {
        User activeAdmin1 = saveUser("active-admin-1", UserStatus.ACTIVE, Set.of(Role.ADMIN));
        User activeAdmin2 = saveUser("active-admin-2", UserStatus.ACTIVE, Set.of(Role.CUSTOMER, Role.ADMIN));
        saveUser("inactive-admin", UserStatus.INACTIVE, Set.of(Role.ADMIN));
        saveUser("banned-admin", UserStatus.BANNED, Set.of(Role.ADMIN));
        saveUser("active-customer", UserStatus.ACTIVE, Set.of(Role.CUSTOMER));
        saveUser("active-organizer", UserStatus.ACTIVE, Set.of(Role.ORGANIZER));

        // Missing or wrong X-Internal-Token -> 403
        mockMvc.perform(get("/api/internal/notification-recipients/admins"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/internal/notification-recipients/admins")
                        .header("X-Internal-Token", "wrong-token"))
                .andExpect(status().isForbidden());

        // Invalid page size -> 400
        mockMvc.perform(get("/api/internal/notification-recipients/admins")
                        .header("X-Internal-Token", "test-internal-secret")
                        .param("limit", "0"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/internal/notification-recipients/admins")
                        .header("X-Internal-Token", "test-internal-secret")
                        .param("limit", "201"))
                .andExpect(status().isBadRequest());

        // Valid token -> returns only active ADMIN IDs
        mockMvc.perform(get("/api/internal/notification-recipients/admins")
                        .header("X-Internal-Token", "test-internal-secret"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$", containsInAnyOrder(activeAdmin1.getId(), activeAdmin2.getId())));

        // Respects limit parameter
        mockMvc.perform(get("/api/internal/notification-recipients/admins")
                        .header("X-Internal-Token", "test-internal-secret")
                        .param("limit", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)));
    }

    private User saveUser(String prefix, UserStatus status, Set<Role> roles) {
        String uid = prefix + "-" + UUID.randomUUID();
        return userRepository.saveAndFlush(User.builder()
                .keycloakId("kc-" + uid)
                .email(uid + "@example.com")
                .status(status)
                .roles(roles)
                .build());
    }
}
