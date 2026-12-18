package com.haloticket.event_service.blog;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.event_service.blog.entity.BlogNotificationOutbox;
import com.haloticket.event_service.blog.repository.BlogNotificationOutboxRepository;
import com.haloticket.event_service.blog.service.BlogNotificationOutboxPublisher;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.serializer.JsonSerializer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class DirectNotificationOutboxTest {
    @Test
    @SuppressWarnings("unchecked")
    void changeRequestArrivesAsAnObjectAfterKafkaSerialization() throws Exception {
        var mapper = new ObjectMapper();
        var repo = mock(BlogNotificationOutboxRepository.class);
        KafkaTemplate<String, Object> kafka = mock(KafkaTemplate.class);
        var publisher = new BlogNotificationOutboxPublisher(repo, kafka, mapper, null, null);
        var item = BlogNotificationOutbox.builder().postId("btc").deliveryChannel("DIRECT")
                .payload(mapper.createObjectNode().put("recipientUserId", "btc")
                        .put("type", "EVENT_CHANGES_REQUESTED").put("variables", "{\"eventId\":\"ev1\"}").toString())
                .build();
        when(repo.lockDue(any(), any())).thenReturn(List.of(item));
        String topic = "haloticket.direct.notification.v1";
        when(kafka.send(eq(topic), eq("btc"), any())).thenReturn(CompletableFuture.completedFuture(null));
        assertThat(publisher.publishDue()).isOne();
        var payload = ArgumentCaptor.forClass(Object.class);
        verify(kafka).send(eq(topic), eq("btc"), payload.capture());
        try (var serializer = new JsonSerializer<>()) {
            var received = mapper.readTree(serializer.serialize(topic, payload.getValue()));
            assertThat(received.path("recipientUserId").asText()).isEqualTo("btc");
            assertThat(received.path("type").asText()).isEqualTo("EVENT_CHANGES_REQUESTED");
            assertThat(mapper.readTree(received.path("variables").asText()).path("eventId").asText()).isEqualTo("ev1");
        }
    }
}
