package com.haloticket.event_service.event.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.event_service.event.entity.Event;
import com.haloticket.event_service.event.model.EventApprovalStatus;
import com.haloticket.event_service.event.repository.EventRepository;
import com.haloticket.event_service.member.entity.StaffAssignment;
import com.haloticket.event_service.member.model.StaffAssignmentStatus;
import com.haloticket.event_service.member.model.StaffRole;
import com.haloticket.event_service.member.repository.StaffAssignmentRepository;
import com.haloticket.event_service.shared.client.NotificationServiceClient;
import com.haloticket.event_service.shared.client.TicketServiceClient;
import com.haloticket.event_service.shared.client.UserInternalServiceClient;
import com.haloticket.event_service.shared.client.UserServiceClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What the organiser is told when an event is approved or rejected: the reason, what to fix and where to open the event. */
@ExtendWith(MockitoExtension.class)
class EventDecisionNotificationTest {
    @Mock EventRepository eventRepository;
    @Mock TicketServiceClient ticketClient;
    @Mock UserServiceClient userClient;
    @Mock UserInternalServiceClient userInternalClient;
    @Mock StaffAssignmentRepository staffAssignmentRepository;
    @Mock NotificationServiceClient notificationClient;

    EventApprovalService service;

    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void wire() {
        EventResponseMapper mapper = new EventResponseMapper(
                eventRepository, staffAssignmentRepository, ticketClient, json);
        EventNotificationSupport notifications = new EventNotificationSupport(
                staffAssignmentRepository, json, notificationClient,
                (org.springframework.kafka.core.KafkaTemplate<String, Object>) null);
        service = new EventApprovalService(
                eventRepository, staffAssignmentRepository, userClient, userInternalClient,
                (com.haloticket.event_service.shared.client.BookingInternalServiceClient) null,
                mapper, notifications);

        Event event = Event.builder().id("ev1").title("Đêm nhạc").eventApprovalStatus(EventApprovalStatus.PENDING).build();
        when(eventRepository.findById("ev1")).thenReturn(Optional.of(event));
        when(eventRepository.save(any(Event.class))).thenAnswer(call -> call.getArgument(0));
        StaffAssignment owner = mock(StaffAssignment.class);
        when(owner.getRole()).thenReturn(StaffRole.OWNER);
        when(owner.getStatus()).thenReturn(StaffAssignmentStatus.ACTIVE);
        when(owner.getUserId()).thenReturn("owner-1");
        when(staffAssignmentRepository.findByEventId("ev1")).thenReturn(List.of(owner));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> sentNotification() {
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(notificationClient).publishNotification(captor.capture());
        return captor.getValue();
    }

    @Test
    void aRejectionTellsTheOrganiserTheReasonWhatToFixAndWhereToOpenTheEvent() throws Exception {
        String notes = "{\"flaggedFields\":[\"title\",\"dates\",\"hacker\"],\"noteText\":\"Sửa lại mô tả\","
                + "\"flaggedQuotes\":[{\"field\":\"description\",\"text\":\"bán vũ khí\"}]}";

        service.rejectEvent("ev1", "Mô tả quảng cáo hàng cấm", notes, false);

        Map<String, Object> sent = sentNotification();
        assertThat(sent.get("userId")).isEqualTo("owner-1");
        assertThat(sent.get("type")).isEqualTo("EVENT_REJECTED");
        String message = String.valueOf(sent.get("message"));
        assertThat(message).contains("Mô tả quảng cáo hàng cấm").contains("Mục cần sửa").contains("Tên & Mô tả").contains("Thời gian");
        assertThat(message).doesNotContain("hacker");
        JsonNode variables = json.readTree(String.valueOf(sent.get("variables")));
        assertThat(variables.path("eventId").asText()).isEqualTo("ev1");
        assertThat(variables.path("link").asText()).isEqualTo("/organizer/events/ev1/manage/edit");
        assertThat(variables.path("flaggedFields")).extracting(JsonNode::asText).containsExactly("title", "dates"); // unknown names dropped
    }

    @Test
    void aRejectionWithoutAnyFlagStillCarriesTheEventId() throws Exception {
        service.rejectEvent("ev1", null, "not json at all", false);

        Map<String, Object> sent = sentNotification();
        assertThat(String.valueOf(sent.get("message"))).contains("Cần chỉnh sửa lại thông tin").doesNotContain("Mục cần sửa");
        JsonNode variables = json.readTree(String.valueOf(sent.get("variables")));
        assertThat(variables.path("eventId").asText()).isEqualTo("ev1");
        assertThat(variables.has("flaggedFields")).isFalse();
    }

    @Test
    void aVeryLongReasonIsShortenedInTheNotificationButKeptWhole() {
        String longReason = "x".repeat(2000);

        service.rejectEvent("ev1", longReason, null, false);

        assertThat(String.valueOf(sentNotification().get("message")).length()).isLessThan(900);
        ArgumentCaptor<Event> saved = ArgumentCaptor.forClass(Event.class);
        verify(eventRepository).save(saved.capture());
        assertThat(saved.getValue().getRejectionReason()).hasSize(2000);
    }

    @Test
    void revisionOfAPublishedEventOpensItsManagementEditor() throws Exception {
        eventRepository.findById("ev1").orElseThrow().setEventApprovalStatus(EventApprovalStatus.UPDATE_PENDING);
        service.rejectEvent("ev1", "Kiểm tra thời gian", null, true);
        var variables = json.readTree((String) sentNotification().get("variables"));
        assertThat(variables.path("eventUpdate").asBoolean()).isTrue();
    }

    @Test
    void revisionRequestsPreserveTheReasonAndSendTheirOwnNotification() throws Exception {
        service.rejectEvent("ev1", "Bổ sung thông tin liên hệ", null, true);

        assertThat(sentNotification().get("type")).isEqualTo("EVENT_CHANGES_REQUESTED");
        Event changed = eventRepository.findById("ev1").orElseThrow();
        assertThat(changed.getEventApprovalStatus()).isEqualTo(EventApprovalStatus.REJECTED);
        JsonNode decision = json.readTree(changed.getModerationHistory()).get(0);
        assertThat(decision.path("action").asText()).isEqualTo("CHANGES_REQUESTED");
        assertThat(decision.path("reason").asText()).isEqualTo("Bổ sung thông tin liên hệ");
    }

    @Test
    void anApprovalAlsoCarriesTheEventId() throws Exception {
        service.approveEvent("ev1");

        Map<String, Object> sent = sentNotification();
        assertThat(sent.get("type")).isEqualTo("EVENT_APPROVED");
        assertThat(json.readTree(String.valueOf(sent.get("variables"))).path("eventId").asText()).isEqualTo("ev1");
    }
}
