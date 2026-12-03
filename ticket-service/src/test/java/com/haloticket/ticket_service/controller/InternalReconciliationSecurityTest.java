package com.haloticket.ticket_service.controller;

import com.haloticket.ticket_service.config.SecurityConfig;
import com.haloticket.ticket_service.repository.TicketRepository;
import com.haloticket.ticket_service.repository.TicketTypeRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(value = InternalReconciliationController.class,
        properties = "ticket.stock-reservation.internal-token=test-stock-token")
@ContextConfiguration(classes = {InternalReconciliationController.class, SecurityConfig.class})
class InternalReconciliationSecurityTest {
    private static final String STOCK_URL = "/api/internal/tickets/stock-reconciliation/unknown";
    private static final String TOKEN_HEADER = "X-Internal-Token";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder jwtDecoder;
    @MockitoBean TicketRepository tickets;
    @MockitoBean TicketTypeRepository ticketTypes;

    @Test
    void stockReadUsesServiceAuthentication() throws Exception {
        mvc.perform(get(STOCK_URL)).andExpect(status().isForbidden());
        mvc.perform(get(STOCK_URL).header(TOKEN_HEADER, "test-stock-token")).andExpect(status().isNotFound());
    }

    @Test
    void stockFixesUseServiceAuthentication() throws Exception {
        mvc.perform(post(STOCK_URL + "/fix").header(TOKEN_HEADER, "wrong")).andExpect(status().isForbidden());
        mvc.perform(post(STOCK_URL + "/fix").header(TOKEN_HEADER, "test-stock-token")).andExpect(status().isNotFound());
        mvc.perform(post(STOCK_URL + "/fix-confirmed").param("initial", "20").param("remaining", "10")
                .param("held", "0").param("issued", "10")).andExpect(status().isForbidden());
        mvc.perform(post(STOCK_URL + "/fix-confirmed").param("initial", "20").param("remaining", "10")
                .param("held", "0").param("issued", "10").header(TOKEN_HEADER, "test-stock-token"))
                .andExpect(status().isNotFound());
    }
}
