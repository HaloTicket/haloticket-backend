package com.haloticket.marketplace_service.controller;

import com.haloticket.marketplace_service.client.AdminTransferDirectoryClient;
import com.haloticket.marketplace_service.client.AdminTransferUserClient;
import com.haloticket.marketplace_service.entity.TicketListing;
import com.haloticket.marketplace_service.entity.TicketMemberSnapshot;
import com.haloticket.marketplace_service.entity.TicketTransfer;
import com.haloticket.marketplace_service.enums.ListingStatus;
import com.haloticket.marketplace_service.enums.TransferStatus;
import com.haloticket.marketplace_service.enums.TransferType;
import com.haloticket.marketplace_service.repository.TicketListingRepository;
import com.haloticket.marketplace_service.repository.TicketTransferRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:admin_transfer;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.kafka.listener.auto-startup=false",
        "spring.kafka.bootstrap-servers=127.0.0.1:1",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false"
})
@Transactional
class AdminTransferApiTest {
    @Autowired private WebApplicationContext context;
    @Autowired private TicketListingRepository listings;
    @Autowired private TicketTransferRepository gifts;
    @MockitoBean private AdminTransferDirectoryClient events;
    @MockitoBean private AdminTransferUserClient users;
    @MockitoBean private JwtDecoder decoder;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        when(events.events(anyString(), eq("ALL"))).thenReturn(List.of(
                new AdminTransferDirectoryClient.Event("show", "Acoustic Night", "org", "Organizer", List.of())));
        when(users.users(anyString(), anyString(), anyInt(), anyInt()))
                .thenReturn(new AdminTransferUserClient.Users(List.of(), true));
    }

    @Test
    void authorizedListingFiltersFindMemberTicketsAndPreserveChipCounts() throws Exception {
        fixture(ListingStatus.ACTIVE, "seat-78");
        fixture(ListingStatus.SOLD, "seat-79");

        mvc.perform(get("/api/marketplace/admin/transfers/listings")
                        .with(admin()).queryParam("q", "seat-78").queryParam("status", "SOLD")
                        .queryParam("eventId", "show").queryParam("page", "0").queryParam("size", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page.totalElements").value(0))
                .andExpect(jsonPath("$.counts.ALL").value(1))
                .andExpect(jsonPath("$.counts.ACTIVE").value(1))
                .andExpect(jsonPath("$.eventOptions[0].name").value("Acoustic Night"));
    }

    @Test
    void ordinaryPendingRequestsDoNotCountAsAdminIssues() throws Exception {
        fixture(ListingStatus.PENDING_APPROVAL, "seat-80");
        gifts.saveAndFlush(TicketTransfer.builder().ticketId("gift").eventId("show").fromUserId("sender")
                .type(TransferType.GIFT).status(TransferStatus.PENDING).sagaId("gift-saga").build());
        mvc.perform(get("/api/marketplace/admin/transfers/issues/count").with(admin()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.openCount").value(0));
        mvc.perform(get("/api/marketplace/admin/transfers/overview").with(admin())
                        .queryParam("from", "2026-12-01").queryParam("to", "2026-12-03"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.current.resales").value(0))
                .andExpect(jsonPath("$.current.gifts").value(0));
    }

    @Test
    void publicEventsCountTicketsAndExcludeUnavailableListings() throws Exception {
        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        publicListing("bundle", 3, 350_000, ListingStatus.ACTIVE, now.minusSeconds(60), null);
        publicListing("single", 1, 300_000, ListingStatus.ACTIVE, now, null);
        publicListing("expired", 8, 100_000, ListingStatus.ACTIVE, now, now.minusSeconds(1));
        publicListing("held", 2, 100_000, ListingStatus.RESERVED, now, null);
        publicListing("draft", 3, 100_000, ListingStatus.ACTIVE, null, null);
        publicListing("empty", 0, 100_000, ListingStatus.ACTIVE, now, null);

        mvc.perform(get("/api/marketplace/events"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].eventId").value("show"))
                .andExpect(jsonPath("$[0].activeListings").value(2))
                .andExpect(jsonPath("$[0].availableTickets").value(4))
                .andExpect(jsonPath("$[0].firstPublishedAt").value(now.minusSeconds(60).toString()))
                .andExpect(jsonPath("$[0].lastPublishedAt").value(now.toString()))
                .andExpect(jsonPath("$[0].minPrice").value(300_000));
    }

    private void publicListing(String id, int quantity, int price, ListingStatus status,
                               Instant publishedAt, Instant expiresAt) {
        listings.saveAndFlush(TicketListing.builder().sellerId("seller").eventId("show").ticketId("ticket-" + id)
                .sagaId("saga-" + id).status(status).price(BigDecimal.valueOf(price))
                .quantity(quantity).publishedAt(publishedAt).expiresAt(expiresAt).build());
    }

    private void fixture(ListingStatus status, String memberId) {
        var members = new ArrayList<TicketMemberSnapshot>();
        members.add(new TicketMemberSnapshot(memberId, "tier", null, "Standard",
                null, null, null, BigDecimal.valueOf(300_000), false));
        listings.saveAndFlush(TicketListing.builder().sellerId("seller").eventId("show").ticketId("main-" + memberId)
                .sagaId("saga-" + memberId).status(status).price(BigDecimal.valueOf(300_000)).members(members).build());
    }

    private static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor admin() {
        return jwt().jwt(builder -> builder.subject("admin").claim("roles", List.of("ADMIN")));
    }
}
