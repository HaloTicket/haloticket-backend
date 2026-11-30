package com.haloticket.ticket_service.controller;

import com.haloticket.ticket_service.authz.EventAccessClient;
import com.haloticket.ticket_service.authz.EventScopeProperties;
import com.haloticket.ticket_service.client.EventServiceClient;
import com.haloticket.ticket_service.entity.Checkin;
import com.haloticket.ticket_service.entity.Ticket;
import com.haloticket.ticket_service.entity.TicketType;
import com.haloticket.ticket_service.enums.CheckInStatus;
import com.haloticket.ticket_service.enums.TicketStatus;
import com.haloticket.ticket_service.repository.CheckinRepository;
import com.haloticket.ticket_service.repository.TicketRepository;
import com.haloticket.ticket_service.repository.TicketTypeRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "spring.jpa.show-sql=false"
})
@Transactional(propagation = Propagation.NEVER)
class InternalAttendanceControllerTest {

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @EntityScan("com.haloticket.ticket_service.entity")
    @EnableJpaRepositories("com.haloticket.ticket_service.repository")
    static class TestApp {}

    private static final String TOKEN = "internal-test-secret";
    private static final String H = "X-Internal-Token";

    @Autowired TicketRepository tickets;
    @Autowired TicketTypeRepository types;
    @Autowired CheckinRepository checkins;

    @AfterEach
    void clean() {
        checkins.deleteAll();
        tickets.deleteAll();
        types.deleteAll();
    }

    private MockMvc mvc() {
        EventScopeProperties props = new EventScopeProperties();
        props.setInternalToken(TOKEN);
        EventAccessClient access = new EventAccessClient(mock(EventServiceClient.class), props);
        return MockMvcBuilders.standaloneSetup(new InternalAttendanceController(access, checkins, tickets)).build();
    }

    private TicketType saveType(String eventId, String showtimeId) {
        return types.save(TicketType.builder()
                .eventId(eventId)
                .showtimeId(showtimeId)
                .name("Standard")
                .price(100_000d)
                .initialQuantity(100)
                .totalQuantity(100)
                .reservedQuantity(0)
                .build());
    }

    @Test
    void rejectsMissingOrWrongInternalToken() throws Exception {
        MockMvc mvc = mvc();
        mvc.perform(get("/api/internal/tickets/attendance/events/e1/users/u1"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/internal/tickets/attendance/events/e1/users/u1").header(H, "wrong"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/internal/tickets/attendance/users/u1"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/internal/tickets/attendance/events/e1/attendees"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/internal/tickets/attendance/events/e1/attendees").header(H, "wrong"))
                .andExpect(status().isForbidden());
    }

    @Test
    void verifiesTransferredTicketFreeTicketRevokedTicketAndUncheckedInTicket() throws Exception {
        MockMvc mvc = mvc();
        TicketType tt = saveType("e1", "st-1");

        // 1. Transferred ticket: buyer1 transferred to recipient1, recipient1 checked in
        tickets.save(Ticket.builder()
                .ticketType(tt).eventId("e1").showtimeId("st-1").ownerId("buyer1")
                .bookingId("bk-1").acquisitionType("PRIMARY").status(TicketStatus.TRANSFERED)
                .originalPrice(BigDecimal.valueOf(100_000))
                .issueKey(UUID.randomUUID().toString()).build());
        Ticket transferredTicket = tickets.save(Ticket.builder()
                .ticketType(tt).eventId("e1").showtimeId("st-1").ownerId("recipient1")
                .bookingId("bk-1").acquisitionType("TRANSFER").status(TicketStatus.USED)
                .originalPrice(BigDecimal.valueOf(100_000))
                .issueKey(UUID.randomUUID().toString()).build());
        checkins.save(Checkin.builder()
                .ticket(transferredTicket).eventId("e1").checkedInUserId("recipient1")
                .showtimeId("st-1").status(CheckInStatus.VALID)
                .checkedInAt(LocalDateTime.now().minusHours(2)).build());

        // Original buyer has no valid checkin
        mvc.perform(get("/api/internal/tickets/attendance/events/e1/users/buyer1").header(H, TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasOwnedTicket").value(false))
                .andExpect(jsonPath("$.hasValidCheckin").value(false));

        // Recipient has verified attendance
        mvc.perform(get("/api/internal/tickets/attendance/events/e1/users/recipient1").header(H, TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasOwnedTicket").value(true))
                .andExpect(jsonPath("$.hasValidCheckin").value(true))
                .andExpect(jsonPath("$.verifiedAttendances[0].showtimeId").value("st-1"))
                .andExpect(jsonPath("$.verifiedAttendances[0].freeTicket").value(false));

        // 2. Free ticket checked in
        Ticket freeTicket = tickets.save(Ticket.builder()
                .ticketType(tt).eventId("e2").showtimeId("st-2").ownerId("freeUser")
                .acquisitionType("PRIMARY").status(TicketStatus.USED)
                .originalPrice(BigDecimal.ZERO)
                .issueKey(UUID.randomUUID().toString()).build());
        checkins.save(Checkin.builder()
                .ticket(freeTicket).eventId("e2").checkedInUserId("freeUser")
                .showtimeId("st-2").status(CheckInStatus.VALID)
                .checkedInAt(LocalDateTime.now().minusHours(1)).build());

        mvc.perform(get("/api/internal/tickets/attendance/events/e2/users/freeUser").header(H, TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasValidCheckin").value(true))
                .andExpect(jsonPath("$.verifiedAttendances[0].freeTicket").value(true));

        // 3. Revoked ticket after check-in
        Ticket revokedTicket = tickets.save(Ticket.builder()
                .ticketType(tt).eventId("e1").showtimeId("st-1").ownerId("revokedUser")
                .status(TicketStatus.REVOKED)
                .issueKey(UUID.randomUUID().toString()).build());
        checkins.save(Checkin.builder()
                .ticket(revokedTicket).eventId("e1").checkedInUserId("revokedUser")
                .showtimeId("st-1").status(CheckInStatus.VALID)
                .checkedInAt(LocalDateTime.now().minusHours(1)).build());

        mvc.perform(get("/api/internal/tickets/attendance/events/e1/users/revokedUser").header(H, TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasValidCheckin").value(false))
                .andExpect(jsonPath("$.hasInvalidatedAttendance").value(true));

        // 4. Owned ticket not checked in
        tickets.save(Ticket.builder()
                .ticketType(tt).eventId("e1").showtimeId("st-1").ownerId("notCheckedIn")
                .status(TicketStatus.VALID)
                .issueKey(UUID.randomUUID().toString()).build());

        mvc.perform(get("/api/internal/tickets/attendance/events/e1/users/notCheckedIn").header(H, TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasOwnedTicket").value(true))
                .andExpect(jsonPath("$.hasValidCheckin").value(false));

        // 5. User attendances summary endpoint
        mvc.perform(get("/api/internal/tickets/attendance/users/recipient1").header(H, TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].eventId").value("e1"))
                .andExpect(jsonPath("$[0].showtimeId").value("st-1"));
    }

    @Test
    void listsVerifiedEventAttendeesOrderedAndExcludesInvalidRevokedAndTransferred() throws Exception {
        MockMvc mvc = mvc();
        TicketType tt = saveType("e1", "st-1");

        LocalDateTime t1 = LocalDateTime.of(2026, 11, 20, 18, 0);
        LocalDateTime t2 = LocalDateTime.of(2026, 11, 20, 19, 0);

        // Valid + Used with explicit checkedInUserId (later checkin)
        Ticket validUsed1 = tickets.save(Ticket.builder()
                .ticketType(tt).eventId("e1").showtimeId("st-1").ownerId("owner-1")
                .status(TicketStatus.USED).issueKey(UUID.randomUUID().toString()).build());
        checkins.save(Checkin.builder()
                .ticket(validUsed1).eventId("e1").checkedInUserId("attendee-2")
                .showtimeId("st-1").status(CheckInStatus.VALID).checkedInAt(t2).build());

        // Valid + Used with null checkedInUserId -> falls back to ticket.ownerId (earlier checkin)
        Ticket validUsed2 = tickets.save(Ticket.builder()
                .ticketType(tt).eventId("e1").showtimeId(null).ownerId("attendee-1")
                .status(TicketStatus.USED).issueKey(UUID.randomUUID().toString()).build());
        checkins.save(Checkin.builder()
                .ticket(validUsed2).eventId("e1").checkedInUserId(null)
                .showtimeId(null).status(CheckInStatus.VALID).checkedInAt(t1).build());

        // Excluded: INVALID check-in on USED ticket
        Ticket invalidCheckinTicket = tickets.save(Ticket.builder()
                .ticketType(tt).eventId("e1").showtimeId("st-1").ownerId("invalid-user")
                .status(TicketStatus.USED).issueKey(UUID.randomUUID().toString()).build());
        checkins.save(Checkin.builder()
                .ticket(invalidCheckinTicket).eventId("e1").checkedInUserId("invalid-user")
                .showtimeId("st-1").status(CheckInStatus.INVALID).checkedInAt(t1.plusMinutes(10)).build());

        // Excluded: VALID check-in on REVOKED ticket
        Ticket revokedTicket = tickets.save(Ticket.builder()
                .ticketType(tt).eventId("e1").showtimeId("st-1").ownerId("revoked-user")
                .status(TicketStatus.REVOKED).issueKey(UUID.randomUUID().toString()).build());
        checkins.save(Checkin.builder()
                .ticket(revokedTicket).eventId("e1").checkedInUserId("revoked-user")
                .showtimeId("st-1").status(CheckInStatus.VALID).checkedInAt(t1.plusMinutes(20)).build());

        // Excluded: VALID check-in on TRANSFERED ticket
        Ticket transferredTicket = tickets.save(Ticket.builder()
                .ticketType(tt).eventId("e1").showtimeId("st-1").ownerId("transferred-user")
                .status(TicketStatus.TRANSFERED).issueKey(UUID.randomUUID().toString()).build());
        checkins.save(Checkin.builder()
                .ticket(transferredTicket).eventId("e1").checkedInUserId("transferred-user")
                .showtimeId("st-1").status(CheckInStatus.VALID).checkedInAt(t1.plusMinutes(30)).build());

        // Excluded: blank userId on both checkin and ticket
        Ticket blankOwnerTicket = tickets.save(Ticket.builder()
                .ticketType(tt).eventId("e1").showtimeId("st-1").ownerId("   ")
                .status(TicketStatus.USED).issueKey(UUID.randomUUID().toString()).build());
        checkins.save(Checkin.builder()
                .ticket(blankOwnerTicket).eventId("e1").checkedInUserId("")
                .showtimeId("st-1").status(CheckInStatus.VALID).checkedInAt(t1.plusMinutes(40)).build());

        // Different event should not appear
        Ticket otherEventTicket = tickets.save(Ticket.builder()
                .ticketType(tt).eventId("e2").showtimeId("st-2").ownerId("other-user")
                .status(TicketStatus.USED).issueKey(UUID.randomUUID().toString()).build());
        checkins.save(Checkin.builder()
                .ticket(otherEventTicket).eventId("e2").checkedInUserId("other-user")
                .showtimeId("st-2").status(CheckInStatus.VALID).checkedInAt(t1).build());

        mvc.perform(get("/api/internal/tickets/attendance/events/e1/attendees").header(H, TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].userId").value("attendee-1"))
                .andExpect(jsonPath("$[0].ticketId").value(validUsed2.getId()))
                .andExpect(jsonPath("$[0].showtimeId").value("st-1"))
                .andExpect(jsonPath("$[1].userId").value("attendee-2"))
                .andExpect(jsonPath("$[1].ticketId").value(validUsed1.getId()))
                .andExpect(jsonPath("$[1].showtimeId").value("st-1"));
    }
}
