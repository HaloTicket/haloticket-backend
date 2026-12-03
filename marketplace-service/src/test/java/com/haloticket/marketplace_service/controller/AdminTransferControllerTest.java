package com.haloticket.marketplace_service.controller;

import com.haloticket.marketplace_service.dto.AdminTransferDtos.Action;
import com.haloticket.marketplace_service.service.AdminTransferImpactService;
import com.haloticket.marketplace_service.service.AdminTransferModerationService;
import com.haloticket.marketplace_service.service.AdminTransferQueryService;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AdminTransferControllerTest {
    private final AdminTransferQueryService query = mock(AdminTransferQueryService.class);
    private final AdminTransferModerationService moderation = mock(AdminTransferModerationService.class);
    private final AdminTransferImpactService impact = mock(AdminTransferImpactService.class);
    private final AdminTransferController controller = new AdminTransferController(query, moderation, impact);

    @Test
    void organizerCannotReadOrWriteAdminTransferData() {
        var organizer = token("ORGANIZER");
        assertThatThrownBy(() -> controller.listing(organizer, "id")).isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("403");
        assertThatThrownBy(() -> controller.pause(organizer, "id", new Action("reason", null)))
                .hasMessageContaining("403");
        assertThatThrownBy(() -> controller.policyImpact(null, null)).hasMessageContaining("403");
        verifyNoInteractions(query, moderation, impact);
    }

    @Test
    void auditActorComesFromJwtAndIssueCountUsesAuthorizedSource() {
        var admin = token("ADMIN");
        when(query.issueCount("Bearer token")).thenReturn(2L);
        assertThat(controller.count(admin).openCount()).isEqualTo(2);
        controller.review(admin, "issue", new Action("confirmed", "IN_PROGRESS"));
        verify(moderation).review("actor", "issue", "IN_PROGRESS", "confirmed");
    }

    private static JwtAuthenticationToken token(String role) {
        return new JwtAuthenticationToken(Jwt.withTokenValue("token").header("alg", "none").subject("actor")
                .claim("roles", List.of(role)).build(), List.of());
    }
}
