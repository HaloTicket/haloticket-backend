package com.haloticket.notification_service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.notification_service.client.RecipientDirectory;
import com.haloticket.notification_service.client.UserServiceClient;
import com.haloticket.notification_service.entity.Notification;
import com.haloticket.notification_service.event.InteractionNotificationListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageHeaders;
import org.springframework.messaging.converter.MessageConverter;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@EnabledIfEnvironmentVariable(named = "NOTIFICATION_TEST_MONGODB_URI", matches = ".+")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "notification.announcements.enabled=false",
                "spring.kafka.listener.auto-startup=false",
                "spring.kafka.admin.auto-create=false",
                "eureka.client.enabled=false",
                "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://issuer.example",
                "spring.security.oauth2.resourceserver.jwt.jwk-set-uri=https://issuer.example/jwks"
        }
)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StompWireMongoIntegrationTest {

    private static final String TEST_DB = "notification_stomp_test_" + UUID.randomUUID().toString().replace("-", "");

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        String baseUri = System.getenv("NOTIFICATION_TEST_MONGODB_URI");
        if (baseUri == null || baseUri.isBlank()) {
            return;
        }
        String dbUri = withDatabase(baseUri, TEST_DB);
        registry.add("spring.mongodb.uri", () -> dbUri);
    }

    private static String withDatabase(String uri, String dbName) {
        int queryIdx = uri.indexOf('?');
        String base = queryIdx >= 0 ? uri.substring(0, queryIdx) : uri;
        String query = queryIdx >= 0 ? uri.substring(queryIdx) : "";
        int schemeIdx = base.indexOf("://");
        int slashAfterHost = base.indexOf('/', schemeIdx + 3);
        String prefix = slashAfterHost >= 0 ? base.substring(0, slashAfterHost) : base;
        return prefix + "/" + dbName + query;
    }

    @LocalServerPort
    private int port;

    @Autowired
    private MongoTemplate mongoTemplate;

    @Autowired
    private InteractionNotificationListener interactionListener;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    @MockitoBean
    private UserServiceClient userServiceClient;

    @MockitoBean
    private RecipientDirectory recipientDirectory;

    @BeforeEach
    void setUp() {
        mongoTemplate.remove(new Query(), Notification.class);
        Jwt aliceJwt = new Jwt("alice-token", Instant.now(), Instant.now().plusSeconds(300),
                Map.of("alg", "none"), Map.of("sub", "kc-alice", "roles", List.of("customer")));
        when(jwtDecoder.decode("alice-token")).thenReturn(aliceJwt);
        when(userServiceClient.getOrganizerEligibility("Bearer alice-token"))
                .thenReturn(new UserServiceClient.Eligibility(false, "u-alice"));
        when(recipientDirectory.canonicalIdOrAlias("kc-alice")).thenReturn("u-alice");
        when(recipientDirectory.canonicalIdOrAlias("u-alice")).thenReturn("u-alice");
    }

    @AfterAll
    void dropTestDatabase() {
        if (mongoTemplate != null) {
            mongoTemplate.getDb().drop();
        }
    }

    @Test
    void enforcesJwtConnectSubscriptionAuthzAndDeliversGroupedNotificationsOverWire() throws Exception {
        String wsUrl = "ws://localhost:" + port + "/ws-notifications";
        WebSocketStompClient stompClient = new WebSocketStompClient(new StandardWebSocketClient());
        stompClient.setMessageConverter(new MessageConverter() {
            @Override
            public Object fromMessage(Message<?> message, Class<?> targetClass) {
                Object payload = message.getPayload();
                if (payload instanceof byte[] bytes) {
                    return new String(bytes, StandardCharsets.UTF_8);
                }
                return String.valueOf(payload);
            }

            @Override
            public Message<?> toMessage(Object payload, MessageHeaders headers) {
                throw new UnsupportedOperationException();
            }
        });

        try {
            // 1. Kết nối CONNECT chưa xác thực (thiếu header Authorization) phải thất bại trên kết nối STOMP
            assertThatThrownBy(() -> stompClient
                    .connectAsync(wsUrl, new WebSocketHttpHeaders(), new StompHeaders(), new StompSessionHandlerAdapter() {})
                    .get(5, TimeUnit.SECONDS))
                    .isInstanceOf(Exception.class);

            // 2. SUBSCRIBE trái phép vào topic của người dùng khác phải trả về khung lỗi STOMP ERROR
            CompletableFuture<String> authzError = new CompletableFuture<>();
            StompHeaders badSubConnectHeaders = new StompHeaders();
            badSubConnectHeaders.add("Authorization", "Bearer alice-token");
            StompSession unauthorizedSession = stompClient.connectAsync(
                    wsUrl,
                    new WebSocketHttpHeaders(),
                    badSubConnectHeaders,
                    new StompSessionHandlerAdapter() {
                        @Override
                        public void handleFrame(StompHeaders headers, Object payload) {
                            if (headers != null) {
                                authzError.complete(headers.getFirst("message"));
                            }
                        }

                        @Override
                        public void handleException(StompSession session, StompCommand command, StompHeaders headers,
                                                    byte[] payload, Throwable exception) {
                            authzError.completeExceptionally(exception);
                        }

                        @Override
                        public void handleTransportError(StompSession session, Throwable exception) {
                            authzError.complete(exception.getMessage());
                        }
                    }).get(5, TimeUnit.SECONDS);

            unauthorizedSession.subscribe("/topic/user-notifications/u-bob", new StompFrameHandler() {
                @Override
                public Type getPayloadType(StompHeaders headers) {
                    return String.class;
                }

                @Override
                public void handleFrame(StompHeaders headers, Object payload) {
                    // Không được phép nhận bất kỳ khung dữ liệu nào
                }
            });
            assertThat(authzError.get(5, TimeUnit.SECONDS)).isNotBlank();

            // 2b. SUBSCRIBE trái phép vào topic nhân sự của người dùng khác cũng phải trả về STOMP ERROR
            CompletableFuture<String> staffAuthzError = new CompletableFuture<>();
            StompSession unauthorizedStaffSession = stompClient.connectAsync(
                    wsUrl,
                    new WebSocketHttpHeaders(),
                    badSubConnectHeaders,
                    new StompSessionHandlerAdapter() {
                        @Override
                        public void handleFrame(StompHeaders headers, Object payload) {
                            if (headers != null) {
                                staffAuthzError.complete(headers.getFirst("message"));
                            }
                        }

                        @Override
                        public void handleException(StompSession session, StompCommand command, StompHeaders headers,
                                                    byte[] payload, Throwable exception) {
                            staffAuthzError.completeExceptionally(exception);
                        }

                        @Override
                        public void handleTransportError(StompSession session, Throwable exception) {
                            staffAuthzError.complete(exception.getMessage());
                        }
                    }).get(5, TimeUnit.SECONDS);

            unauthorizedStaffSession.subscribe("/topic/staff-notifications/u-bob", new StompFrameHandler() {
                @Override
                public Type getPayloadType(StompHeaders headers) {
                    return String.class;
                }

                @Override
                public void handleFrame(StompHeaders headers, Object payload) {
                    // Không được phép nhận bất kỳ khung dữ liệu nào
                }
            });
            assertThat(staffAuthzError.get(5, TimeUnit.SECONDS)).isNotBlank();

            // 3. CONNECT bằng JWT hợp lệ và SUBSCRIBE vào các topic người dùng & nhân sự theo bí danh đã xác thực
            BlockingQueue<String> userFrames = new LinkedBlockingQueue<>();
            BlockingQueue<String> staffFrames = new LinkedBlockingQueue<>();
            CompletableFuture<Throwable> sessionError = new CompletableFuture<>();
            StompHeaders validConnectHeaders = new StompHeaders();
            validConnectHeaders.add("Authorization", "Bearer alice-token");
            StompSession session = stompClient.connectAsync(
                    wsUrl,
                    new WebSocketHttpHeaders(),
                    validConnectHeaders,
                    new StompSessionHandlerAdapter() {
                        @Override
                        public void handleException(StompSession session, StompCommand command, StompHeaders headers,
                                                    byte[] payload, Throwable exception) {
                            sessionError.complete(exception);
                        }

                        @Override
                        public void handleTransportError(StompSession session, Throwable exception) {
                            sessionError.complete(exception);
                        }
                    }).get(5, TimeUnit.SECONDS);

            session.subscribe("/topic/user-notifications/u-alice", new StompFrameHandler() {
                @Override
                public Type getPayloadType(StompHeaders headers) {
                    return String.class;
                }

                @Override
                public void handleFrame(StompHeaders headers, Object payload) {
                    if (payload instanceof String text) {
                        userFrames.add(text);
                    }
                }
            });
            session.subscribe("/topic/staff-notifications/u-alice", new StompFrameHandler() {
                @Override
                public Type getPayloadType(StompHeaders headers) {
                    return String.class;
                }

                @Override
                public void handleFrame(StompHeaders headers, Object payload) {
                    if (payload instanceof String text) {
                        staffFrames.add(text);
                    }
                }
            });

            // Chờ ngắn để SimpleBroker hoàn tất đăng ký subscription trước khi phát thông báo
            Thread.sleep(150);

            // Thông báo vận hành STAFF (REVIEW_CREATED) chỉ được định tuyến tới /topic/staff-notifications/u-alice
            interactionListener.onInteractionNotification(new ConsumerRecord<>(
                    "haloticket.interaction.notification.v1", 0, 1L, "rev-1", """
                    {"notificationEventId":"REVIEW_CREATED:rev-1:u-alice","eventType":"REVIEW_CREATED",
                    "recipientUserId":"kc-alice","eventId":"ev-stomp-1","eventTitle":"Đêm Nhạc STOMP",
                    "reviewId":"rev-1","organizerId":"org-1","organizerName":"Halo Live","actorName":"Minh","rating":5}
                    """));

            String frame1Raw = staffFrames.poll(5, TimeUnit.SECONDS);
            assertThat(frame1Raw).isNotNull();
            JsonNode frame1 = objectMapper.readTree(frame1Raw);
            assertThat(frame1.path("inboxCategory").asText()).isEqualTo("INTERACTION");
            assertThat(frame1.path("visibility").asText()).isEqualTo("STAFF");
            assertThat(frame1.path("source").asText()).isEqualTo("ORGANIZER");
            assertThat(frame1.path("groupKey").asText()).isEqualTo("REVIEW_CREATED:ev-stomp-1");
            assertThat(frame1.path("aggregatedCount").asInt()).isEqualTo(1);
            assertThat(frame1.path("organizerId").asText()).isEqualTo("org-1");
            assertThat(frame1.path("organizerName").asText()).isEqualTo("Halo Live");
            assertThat(userFrames.poll(200, TimeUnit.MILLISECONDS)).isNull();

            interactionListener.onInteractionNotification(new ConsumerRecord<>(
                    "haloticket.interaction.notification.v1", 0, 2L, "rev-2", """
                    {"notificationEventId":"REVIEW_CREATED:rev-2:u-alice","eventType":"REVIEW_CREATED",
                    "recipientUserId":"kc-alice","eventId":"ev-stomp-1","eventTitle":"Đêm Nhạc STOMP",
                    "reviewId":"rev-2","organizerId":"org-1","organizerName":"Halo Live","actorName":"Lan","rating":4}
                    """));

            String frame2Raw = staffFrames.poll(5, TimeUnit.SECONDS);
            assertThat(frame2Raw).isNotNull();
            JsonNode frame2 = objectMapper.readTree(frame2Raw);
            assertThat(frame2.path("id").asText()).isEqualTo(frame1.path("id").asText());
            assertThat(frame2.path("visibility").asText()).isEqualTo("STAFF");
            assertThat(frame2.path("aggregatedCount").asInt()).isEqualTo(2);
            assertThat(frame2.path("title").asText()).contains("2");

            // Phát lại rev-2 không được tạo thêm khung STOMP nào nữa
            interactionListener.onInteractionNotification(new ConsumerRecord<>(
                    "haloticket.interaction.notification.v1", 0, 2L, "rev-2", """
                    {"notificationEventId":"REVIEW_CREATED:rev-2:u-alice","eventType":"REVIEW_CREATED",
                    "recipientUserId":"kc-alice","eventId":"ev-stomp-1","eventTitle":"Đêm Nhạc STOMP",
                    "reviewId":"rev-2","organizerId":"org-1","organizerName":"Halo Live","actorName":"Lan","rating":4}
                    """));
            assertThat(staffFrames.poll(300, TimeUnit.MILLISECONDS)).isNull();

            // Thông báo PUBLIC (FOLLOWED_POST_PUBLISHED) chỉ được định tuyến tới /topic/user-notifications/u-alice
            interactionListener.onInteractionNotification(new ConsumerRecord<>(
                    "haloticket.interaction.notification.v1", 0, 3L, "post-1", """
                    {"notificationEventId":"FOLLOWED_POST_PUBLISHED:post-1:u-alice","eventType":"FOLLOWED_POST_PUBLISHED",
                    "recipientUserId":"kc-alice","organizerId":"org-1","organizerName":"Halo Live",
                    "postId":"post-1","postSlug":"hau-truong","postTitle":"Hậu trường STOMP"}
                    """));

            String publicFrameRaw = userFrames.poll(5, TimeUnit.SECONDS);
            assertThat(publicFrameRaw).isNotNull();
            JsonNode publicFrame = objectMapper.readTree(publicFrameRaw);
            assertThat(publicFrame.path("type").asText()).isEqualTo("FOLLOWED_POST_PUBLISHED");
            assertThat(publicFrame.path("visibility").asText()).isEqualTo("PUBLIC");
            assertThat(publicFrame.path("source").asText()).isEqualTo("HALOTICKET");
            assertThat(staffFrames.poll(200, TimeUnit.MILLISECONDS)).isNull();

            session.disconnect();
        } finally {
            stompClient.stop();
        }
    }
}
