package com.haloticket.notification_service.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.notification_service.client.AnnouncementDirectoryClient.RecipientContact;
import com.haloticket.notification_service.client.RecipientDirectory;
import com.haloticket.notification_service.service.NotificationService;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import java.util.List;
import java.util.Map;
import static org.mockito.Mockito.*;

class PayoutNotificationListenerTest {
    private final NotificationService notifications = mock(NotificationService.class);
    private final RecipientDirectory directory = mock(RecipientDirectory.class);
    private final NotificationEmailSender mail = mock(NotificationEmailSender.class);
    private final MongoTemplate mongo = mock(MongoTemplate.class);
    private final PayoutNotificationListener listener = new PayoutNotificationListener(new ObjectMapper(), notifications, directory, mail, mongo);
    private final String request = """
        {"changeId":"change-1","payoutId":"p-1","organizerId":"owner","amount":7695000,"status":"REQUESTED"}
        """;

    @Test void notifiesBothInboxesWithDistinctStableIds() throws Exception {
        listener.inbox(request);
        verify(notifications).publishDirectEvent(eq("payout:change-1:admin"), eq("ADMIN"), eq("PAYOUT_REQUESTED"),
                anyString(), contains("7.695.000"), contains("p-1"));
        verify(notifications).publishDirectEvent(eq("payout:change-1:owner"), eq("owner"), eq("PAYOUT_REQUESTED"),
                anyString(), contains("7.695.000"), contains("p-1"));
        verifyNoInteractions(mail);
    }

    @Test void completionOnlyGoesToOwnerAndEmailReplayIsSkipped() throws Exception {
        var payload = request.replace("REQUESTED", "COMPLETED");
        listener.inbox(payload);
        verify(notifications).publishDirectEvent(anyString(), eq("owner"), eq("PAYOUT_COMPLETED"),
                anyString(), anyString(), contains("p-1"));
        verifyNoMoreInteractions(notifications);
        when(directory.canonicalIdOrAlias("owner")).thenReturn("canonical");
        when(directory.recipientContacts(List.of("canonical"))).thenReturn(Map.of("canonical",
                new RecipientContact("canonical","organizer@example.test","BTC")));
        when(mongo.exists(any(Query.class), eq("payout_email_receipts"))).thenReturn(false, true);
        listener.email(payload);
        listener.email(payload);
        verify(mail).sendPayoutConfirmation(eq("organizer@example.test"), eq("BTC"), contains("chi trả"), contains("p-1"), eq("p-1"));
        verify(mongo).insert(any(org.bson.Document.class), eq("payout_email_receipts"));
    }
}
