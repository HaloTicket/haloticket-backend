package com.haloticket.event_service.interaction.service;

import com.haloticket.event_service.bootstrap.DataInitializer;
import com.haloticket.event_service.interaction.config.InteractionMongoIndexInitializer;
import com.haloticket.event_service.interaction.document.RatingSummaryDocument;
import com.haloticket.event_service.interaction.document.ReviewDocument;
import com.haloticket.event_service.interaction.dto.InteractionDtos.RatingSummaryDto;
import com.haloticket.event_service.interaction.dto.InteractionDtos.UpdateReviewRequest;
import com.haloticket.event_service.interaction.model.InteractionModel.RatingTargetType;
import com.haloticket.event_service.interaction.model.InteractionModel.ReviewStatus;
import com.haloticket.event_service.interaction.repository.RatingSummaryRepository;
import com.haloticket.event_service.interaction.repository.ReviewRepository;
import com.haloticket.event_service.shared.client.InternalUserResponse;
import com.haloticket.event_service.shared.client.TicketAttendanceClient;
import com.haloticket.event_service.shared.client.UserInternalServiceClient;
import com.haloticket.event_service.shared.client.UserServiceClient;
import com.haloticket.event_service.shared.config.DatabaseSchemaInitializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * Kiểm thử tích hợp đồng thời (optimistic CAS) cho {@link RatingSummaryService} trên MongoDB thật cục bộ.
 */
@EnabledIfEnvironmentVariable(named = "INTERACTION_TEST_MONGODB_URI", matches = ".+")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:ratingsummarycas;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "spring.sql.init.mode=never",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "blog.seed-default-categories=false",
        "blog.cache.enabled=false",
        "blog.notification.outbox-poll-ms=600000",
        "interaction.cache.enabled=false",
        "interaction.rate-limit.enabled=false",
        "interaction.notification.outbox-poll-ms=600000",
        "spring.kafka.bootstrap-servers=127.0.0.1:1",
        "spring.kafka.listener.auto-startup=false",
        "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://issuer.example",
        "spring.security.oauth2.resourceserver.jwt.jwk-set-uri=https://issuer.example/jwks"
})
class RatingSummaryConcurrencyMongoTest {

    private static final String TEST_MONGO_DB = "haloticket_rating_cas_test_" + UUID.randomUUID().toString().replace("-", "");

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        String envUri = System.getenv("INTERACTION_TEST_MONGODB_URI");
        final String finalUri;
        if (envUri != null && !envUri.isBlank()) {
            String trimmed = envUri.trim();
            finalUri = trimmed.contains("?") ? trimmed : (trimmed.replaceAll("/$", "") + "/" + TEST_MONGO_DB + "?directConnection=true");
        } else {
            finalUri = "mongodb://localhost:27017/" + TEST_MONGO_DB + "?directConnection=true";
        }
        registry.add("spring.mongodb.uri", () -> finalUri);
        registry.add("spring.mongodb.database", () -> TEST_MONGO_DB);
        registry.add("interaction.mongo.initialize", () -> "true");
    }

    @MockitoBean DataInitializer dataInitializer;
    @MockitoBean DatabaseSchemaInitializer schemaInitializer;
    @MockitoBean UserServiceClient users;
    @MockitoBean UserInternalServiceClient userInternalClient;
    @MockitoBean TicketAttendanceClient ticketAttendanceClient;

    @Autowired RatingSummaryService ratingSummaryService;
    @Autowired ReviewService reviewService;
    @Autowired ReportAndModerationService reportAndModerationService;
    @Autowired RatingSummaryRepository ratingSummaryRepository;
    @Autowired ReviewRepository reviewRepository;
    @Autowired MongoTemplate mongoTemplate;

    private static MongoTemplate staticMongo;

    @BeforeEach
    void setUp() {
        staticMongo = mongoTemplate;
        mongoTemplate.dropCollection("reviews");
        mongoTemplate.dropCollection("review_revisions");
        mongoTemplate.dropCollection("moderation_logs");
        mongoTemplate.dropCollection("rating_summaries");
        InteractionMongoIndexInitializer.ensureIndexes(mongoTemplate);
        ratingSummaryService.setBeforeCasWriteHook(null);
        reviewService.setBeforeUpdateReviewWriteHook(null);
        when(userInternalClient.getUserById(anyString())).thenAnswer(call -> {
            String id = call.getArgument(0, String.class);
            return InternalUserResponse.builder().id(id).fullName("Name " + id).email(id + "@example.com").status("ACTIVE").build();
        });
    }

    @AfterEach
    void tearDown() {
        ratingSummaryService.setBeforeCasWriteHook(null);
        reviewService.setBeforeUpdateReviewWriteHook(null);
        SecurityContextHolder.clearContext();
    }

    @AfterAll
    static void dropTestMongoDb() {
        if (staticMongo != null) {
            staticMongo.getDb().drop();
        }
    }

    @Test
    void eventSummary_staleConcurrentRecompute_doesNotOverwriteNewerSummary() throws Exception {
        String eventA = "event-" + UUID.randomUUID();
        String orgA = "org-" + UUID.randomUUID();

        reviewRepository.save(ReviewDocument.builder()
                .eventId(eventA)
                .organizerId(orgA)
                .userId("user-1")
                .rating(5)
                .status(ReviewStatus.PUBLISHED)
                .createdAt(Instant.now())
                .build());

        RatingSummaryDocument initial = ratingSummaryService.recomputeEventSummary(eventA);
        assertThat(initial.getRevision()).isEqualTo(1L);
        assertThat(initial.getTotalReviews()).isEqualTo(1L);
        assertThat(initial.getRatingSum()).isEqualTo(5L);
        assertThat(initial.getAverageRating()).isEqualTo(5.0);

        CountDownLatch t1Entered = new CountDownLatch(1);
        CountDownLatch releaseT1 = new CountDownLatch(1);
        AtomicInteger callCount = new AtomicInteger(0);

        ratingSummaryService.setBeforeCasWriteHook((targetType, targetId) -> {
            if (targetType == RatingTargetType.EVENT && eventA.equals(targetId)) {
                int call = callCount.incrementAndGet();
                if (call == 1) {
                    t1Entered.countDown();
                    try {
                        if (!releaseT1.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Timed out waiting to release thread 1");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                }
            }
        });

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<RatingSummaryDocument> t1Future = executor.submit(() -> ratingSummaryService.recomputeEventSummary(eventA));
            assertThat(t1Entered.await(10, TimeUnit.SECONDS)).isTrue();

            reviewRepository.save(ReviewDocument.builder()
                    .eventId(eventA)
                    .organizerId(orgA)
                    .userId("user-2")
                    .rating(1)
                    .status(ReviewStatus.PUBLISHED)
                    .createdAt(Instant.now())
                    .build());

            RatingSummaryDocument t2Summary = executor.submit(() -> ratingSummaryService.recomputeEventSummary(eventA))
                    .get(10, TimeUnit.SECONDS);
            assertThat(t2Summary.getRevision()).isEqualTo(2L);
            assertThat(t2Summary.getTotalReviews()).isEqualTo(2L);
            assertThat(t2Summary.getRatingSum()).isEqualTo(6L);
            assertThat(t2Summary.getAverageRating()).isEqualTo(3.0);

            releaseT1.countDown();
            RatingSummaryDocument t1Summary = t1Future.get(10, TimeUnit.SECONDS);
            assertThat(t1Summary.getTotalReviews()).isEqualTo(2L);
            assertThat(t1Summary.getAverageRating()).isEqualTo(3.0);
        }

        RatingSummaryDocument persisted = ratingSummaryRepository
                .findByTargetTypeAndTargetId(RatingTargetType.EVENT, eventA)
                .orElseThrow();
        assertThat(persisted.getTotalReviews()).isEqualTo(2L);
        assertThat(persisted.getRatingSum()).isEqualTo(6L);
        assertThat(persisted.getAverageRating()).isEqualTo(3.0);
        assertThat(persisted.getDistribution().get("5")).isEqualTo(1L);
        assertThat(persisted.getDistribution().get("1")).isEqualTo(1L);
        assertThat(persisted.getRevision()).isGreaterThanOrEqualTo(3L);
        assertThat(callCount.get()).isEqualTo(3);
    }

    @Test
    void organizerSummary_staleConcurrentRecompute_insertAndUpdateRacesPreserveLatestWeightedSummary() throws Exception {
        String eventA = "eventA-" + UUID.randomUUID();
        String eventB = "eventB-" + UUID.randomUUID();
        String orgA = "org-" + UUID.randomUUID();

        // Part A: Initial insert race
        ReviewDocument review1 = reviewRepository.save(ReviewDocument.builder()
                .eventId(eventA)
                .organizerId(orgA)
                .userId("user-1")
                .rating(5)
                .status(ReviewStatus.PUBLISHED)
                .createdAt(Instant.now())
                .build());
        assertThat(review1.getId()).isNotBlank();

        CountDownLatch t1InsertEntered = new CountDownLatch(1);
        CountDownLatch releaseT1Insert = new CountDownLatch(1);
        AtomicInteger insertPhaseCalls = new AtomicInteger(0);

        ratingSummaryService.setBeforeCasWriteHook((targetType, targetId) -> {
            if (targetType == RatingTargetType.ORGANIZER && orgA.equals(targetId)) {
                if (insertPhaseCalls.incrementAndGet() == 1) {
                    t1InsertEntered.countDown();
                    try {
                        if (!releaseT1Insert.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Timed out waiting to release thread 1 insert");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                }
            }
        });

        ReviewDocument review2;
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<RatingSummaryDocument> t1Future = executor.submit(() -> ratingSummaryService.recomputeOrganizerSummary(orgA));
            assertThat(t1InsertEntered.await(10, TimeUnit.SECONDS)).isTrue();

            review2 = reviewRepository.save(ReviewDocument.builder()
                    .eventId(eventB)
                    .organizerId(orgA)
                    .userId("user-2")
                    .rating(2)
                    .status(ReviewStatus.PUBLISHED)
                    .createdAt(Instant.now())
                    .build());

            RatingSummaryDocument t2Summary = executor.submit(() -> ratingSummaryService.recomputeOrganizerSummary(orgA))
                    .get(10, TimeUnit.SECONDS);
            assertThat(t2Summary.getRevision()).isEqualTo(1L);
            assertThat(t2Summary.getTotalReviews()).isEqualTo(2L);
            assertThat(t2Summary.getRatingSum()).isEqualTo(7L);
            assertThat(t2Summary.getAverageRating()).isEqualTo(3.5);

            releaseT1Insert.countDown();
            t1Future.get(10, TimeUnit.SECONDS);
        }

        RatingSummaryDocument afterInsertRace = ratingSummaryRepository
                .findByTargetTypeAndTargetId(RatingTargetType.ORGANIZER, orgA)
                .orElseThrow();
        assertThat(afterInsertRace.getTotalReviews()).isEqualTo(2L);
        assertThat(afterInsertRace.getRatingSum()).isEqualTo(7L);
        assertThat(afterInsertRace.getAverageRating()).isEqualTo(3.5);
        assertThat(afterInsertRace.getPositiveReviews()).isEqualTo(1L);
        assertThat(afterInsertRace.getRevision()).isGreaterThanOrEqualTo(2L);

        // Part B: Update race when review2 is hidden concurrently
        CountDownLatch t1UpdateEntered = new CountDownLatch(1);
        CountDownLatch releaseT1Update = new CountDownLatch(1);
        AtomicInteger updatePhaseCalls = new AtomicInteger(0);

        ratingSummaryService.setBeforeCasWriteHook((targetType, targetId) -> {
            if (targetType == RatingTargetType.ORGANIZER && orgA.equals(targetId)) {
                if (updatePhaseCalls.incrementAndGet() == 1) {
                    t1UpdateEntered.countDown();
                    try {
                        if (!releaseT1Update.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Timed out waiting to release thread 1 update");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                }
            }
        });

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<RatingSummaryDocument> t1Future = executor.submit(() -> ratingSummaryService.recomputeOrganizerSummary(orgA));
            assertThat(t1UpdateEntered.await(10, TimeUnit.SECONDS)).isTrue();

            review2.setStatus(ReviewStatus.HIDDEN);
            reviewRepository.save(review2);

            RatingSummaryDocument t2Summary = executor.submit(() -> ratingSummaryService.recomputeOrganizerSummary(orgA))
                    .get(10, TimeUnit.SECONDS);
            assertThat(t2Summary.getTotalReviews()).isEqualTo(1L);
            assertThat(t2Summary.getRatingSum()).isEqualTo(5L);
            assertThat(t2Summary.getAverageRating()).isEqualTo(5.0);

            releaseT1Update.countDown();
            t1Future.get(10, TimeUnit.SECONDS);
        }

        RatingSummaryDocument finalPersisted = ratingSummaryRepository
                .findByTargetTypeAndTargetId(RatingTargetType.ORGANIZER, orgA)
                .orElseThrow();
        assertThat(finalPersisted.getTotalReviews()).isEqualTo(1L);
        assertThat(finalPersisted.getRatingSum()).isEqualTo(5L);
        assertThat(finalPersisted.getAverageRating()).isEqualTo(5.0);
        assertThat(finalPersisted.getPositiveReviews()).isEqualTo(1L);
    }

    @Test
    void authorEditRacingAdminHide_preservesHiddenStatusModerationMetadataAndConsistentSummary() throws Exception {
        String eventA = "eventRace-" + UUID.randomUUID();
        String orgA = "orgRace-" + UUID.randomUUID();

        ReviewDocument seeded = reviewRepository.save(ReviewDocument.builder()
                .eventId(eventA)
                .organizerId(orgA)
                .userId("user-1")
                .rating(5)
                .content("Original text")
                .status(ReviewStatus.PUBLISHED)
                .version(1L)
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build());
        String reviewId = seeded.getId();
        ratingSummaryService.recomputeForReview(eventA, orgA);

        CountDownLatch t1Paused = new CountDownLatch(1);
        CountDownLatch releaseT1 = new CountDownLatch(1);
        reviewService.setBeforeUpdateReviewWriteHook(id -> {
            if (reviewId.equals(id)) {
                t1Paused.countDown();
                try {
                    if (!releaseT1.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to release author edit thread");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
        });

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> t1Future = executor.submit(() -> reviewService.updateReview(
                    reviewId, "user-1", new UpdateReviewRequest(4, "Edited concurrent text", null)));
            assertThat(t1Paused.await(10, TimeUnit.SECONDS)).isTrue();

            executor.submit(() -> {
                SecurityContextHolder.getContext().setAuthentication(
                        new UsernamePasswordAuthenticationToken(
                                "admin-1", "n/a", List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
                try {
                    reportAndModerationService.hideInteraction("REVIEW", reviewId, "admin-1", "Spam violation");
                } finally {
                    SecurityContextHolder.clearContext();
                }
            }).get(10, TimeUnit.SECONDS);

            assertThat(reviewRepository.findById(reviewId).orElseThrow().getStatus()).isEqualTo(ReviewStatus.HIDDEN);
            assertThat(ratingSummaryService.getEventSummary(eventA).totalReviews()).isZero();

            releaseT1.countDown();
            t1Future.get(10, TimeUnit.SECONDS);
        }

        ReviewDocument afterRace = reviewRepository.findById(reviewId).orElseThrow();
        assertThat(afterRace.getStatus()).isEqualTo(ReviewStatus.HIDDEN);
        assertThat(afterRace.getHiddenReason()).isEqualTo("Spam violation");
        assertThat(afterRace.getRating()).isEqualTo(4);
        assertThat(afterRace.getContent()).isEqualTo("Edited concurrent text");
        assertThat(afterRace.getVersion()).isEqualTo(2L);

        RatingSummaryDto eventSummary = ratingSummaryService.getEventSummary(eventA);
        RatingSummaryDto orgSummary = ratingSummaryService.getOrganizerSummary(orgA);
        assertThat(eventSummary.totalReviews()).isZero();
        assertThat(eventSummary.averageRating()).isNull();
        assertThat(orgSummary.totalReviews()).isZero();
        assertThat(orgSummary.averageRating()).isNull();
    }
}
