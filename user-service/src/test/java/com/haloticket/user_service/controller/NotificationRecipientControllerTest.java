package com.haloticket.user_service.controller;

import com.haloticket.user_service.entity.User;
import com.haloticket.user_service.enums.Role;
import com.haloticket.user_service.enums.UserStatus;
import com.haloticket.user_service.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.Set;
import java.util.UUID;

import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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

        // Thiếu hoặc sai X-Internal-Token -> 403
        mockMvc.perform(get("/api/internal/notification-recipients/admins"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/internal/notification-recipients/admins")
                        .header("X-Internal-Token", "wrong-token"))
                .andExpect(status().isForbidden());

        // Kích thước trang không hợp lệ -> 400
        mockMvc.perform(get("/api/internal/notification-recipients/admins")
                        .header("X-Internal-Token", "test-internal-secret")
                        .param("limit", "0"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/internal/notification-recipients/admins")
                        .header("X-Internal-Token", "test-internal-secret")
                        .param("limit", "201"))
                .andExpect(status().isBadRequest());

        // Token hợp lệ -> chỉ trả về danh sách ID admin đang hoạt động
        mockMvc.perform(get("/api/internal/notification-recipients/admins")
                        .header("X-Internal-Token", "test-internal-secret"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$", containsInAnyOrder(activeAdmin1.getId(), activeAdmin2.getId())));

        // Áp dụng đúng tham số limit
        mockMvc.perform(get("/api/internal/notification-recipients/admins")
                        .header("X-Internal-Token", "test-internal-secret")
                        .param("limit", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)));
    }

    @Test
    @Transactional
    void contactsEndpointEnforcesInternalTokenAndReturnsRequestedContacts() throws Exception {
        User u1 = userRepository.saveAndFlush(User.builder()
                .keycloakId("kc-c1-" + UUID.randomUUID())
                .email("contact1-" + UUID.randomUUID() + "@example.com")
                .fullName("Nguyễn Văn A")
                .status(UserStatus.ACTIVE)
                .roles(Set.of(Role.CUSTOMER))
                .build());
        User u2 = userRepository.saveAndFlush(User.builder()
                .keycloakId("kc-c2-" + UUID.randomUUID())
                .email("contact2-" + UUID.randomUUID() + "@example.com")
                .fullName("Trần Thị B")
                .status(UserStatus.ACTIVE)
                .roles(Set.of(Role.ORGANIZER))
                .build());

        // Thiếu token nội bộ -> 403
        mockMvc.perform(post("/api/internal/notification-recipients/contacts")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("[\"" + u1.getId() + "\"]"))
                .andExpect(status().isForbidden());

        // Danh sách rỗng -> trả mảng rỗng
        mockMvc.perform(post("/api/internal/notification-recipients/contacts")
                        .header("X-Internal-Token", "test-internal-secret")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("[]"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        // Trả về email và họ tên tương ứng với các ID yêu cầu
        mockMvc.perform(post("/api/internal/notification-recipients/contacts")
                        .header("X-Internal-Token", "test-internal-secret")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("[\"" + u1.getId() + "\",\"" + u2.getId() + "\",\"missing-id\"]"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[*].id", containsInAnyOrder(u1.getId(), u2.getId())))
                .andExpect(jsonPath("$[*].email", containsInAnyOrder(u1.getEmail(), u2.getEmail())))
                .andExpect(jsonPath("$[*].fullName", containsInAnyOrder("Nguyễn Văn A", "Trần Thị B")));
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
