package com.haloticket.event_service.interaction;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haloticket.event_service.interaction.document.InteractionRisk;
import com.haloticket.event_service.interaction.document.ReviewDocument;
import com.haloticket.event_service.interaction.model.InteractionModel.ReviewStatus;
import com.haloticket.event_service.interaction.service.InteractionHelper;
import com.haloticket.event_service.interaction.service.InteractionRiskService;
import com.haloticket.event_service.interaction.service.InteractionRiskWorker;
import com.haloticket.event_service.shared.authz.EventAccessService;
import com.haloticket.event_service.shared.risk.RiskScanClient;
import com.haloticket.event_service.shared.risk.RiskScanClient.ScanFailure;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.util.Map;
import java.util.UUID;

import static com.haloticket.event_service.interaction.model.InteractionModel.ReportTargetType.REVIEW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "INTERACTION_TEST_MONGODB_URI", matches = ".+")
class InteractionRiskMongoTest {
    @Test
    void staleResultCannotReplaceEditedContentAndRescanKeepsOneAlertPerVersion() throws Exception {
        try (MongoClient client = MongoClients.create(System.getenv("INTERACTION_TEST_MONGODB_URI"))) {
            MongoTemplate mongo = new MongoTemplate(client, "interaction_risk_test_" + UUID.randomUUID().toString().replace("-", ""));
            try {
                var service = new InteractionRiskService(mongo, mock(EventAccessService.class), mock(InteractionHelper.class));
                var scanner = mock(RiskScanClient.class);
                var worker = new InteractionRiskWorker(service, scanner);
                var source = mongo.save(ReviewDocument.builder().id("review-for-risk").userId("author")
                        .content("Old content").rating(1).status(ReviewStatus.PUBLISHED).version(1)
                        .risk(InteractionRisk.queued(false)).build());
                var response = new ObjectMapper().readTree("""
                        {"risk_score":85,"risk_level":"HIGH","complete":false,"coverage":{"rules":true,"ai":"failed"},
                         "reason_items":[],"reasons":["Detected a policy signal"],"ruleset_version":"1"}
                        """);
                when(scanner.leaseSeconds()).thenReturn(120L);
                when(scanner.scan(anyString(), anyString())).thenAnswer(call -> {
                    mongo.updateFirst(Query.query(Criteria.where("_id").is(source.getId())),
                            new Update().set("content", "Edited content").set("risk", InteractionRisk.queued(true))
                                    .inc("version", 1), ReviewDocument.class);
                    return response;
                }).thenReturn(response);

                worker.runOne();
                var edited = mongo.findById(source.getId(), ReviewDocument.class);
                assertThat(edited.getRisk().status()).isEqualTo("STALE");
                assertThat(edited.getRisk().score()).isNull();
                assertThat(edited.getStatus()).isEqualTo(ReviewStatus.PUBLISHED);

                worker.runOne();
                var marked = service.review(REVIEW, source.getId(), edited.getRisk().id(), "admin");
                assertThat(marked).containsEntry("alertStatus", "REVIEWED").containsEntry("risk_score", 85);
                assertThat(service.alerts(null, "INCOMPLETE", "REVIEWED", "riskScore", "DESC", 0, 10).totalItems()).isOne();

                Map<String, Object> repeated = service.rescan(REVIEW, source.getId());
                assertThat(repeated).containsEntry("id", edited.getRisk().id()).containsEntry("status", "QUEUED");
                assertThat(service.rescan(REVIEW, source.getId())).isEqualTo(repeated);
                worker.runOne();
                assertThat(service.alerts(null, "HIGH", "REVIEWED", null, null, 0, 10).totalItems()).isOne();

                var failing = mongo.save(ReviewDocument.builder().id("timeout-risk-review").userId("author")
                        .content("The show started late.").rating(1).status(ReviewStatus.PUBLISHED).version(1)
                        .risk(InteractionRisk.queued(false)).build());
                when(scanner.scan(anyString(), anyString())).thenThrow(new ScanFailure("SCAN_TIMEOUT", true));
                for (int attempt = 0; attempt < 3; attempt++) {
                    worker.runOne();
                    var result = mongo.findById(failing.getId(), ReviewDocument.class);
                    assertThat(result.getStatus()).isEqualTo(ReviewStatus.PUBLISHED);
                    assertThat(result.getRisk().score()).isNull();
                    assertThat(result.getRisk().errorCode()).isEqualTo("SCAN_TIMEOUT");
                    assertThat(result.getRisk().status()).isEqualTo(attempt < 2 ? "QUEUED" : "FAILED");
                    mongo.updateFirst(Query.query(Criteria.where("_id").is(failing.getId())),
                            Update.update("risk.dueAt", java.time.Instant.now().minusSeconds(1)), ReviewDocument.class);
                }
                assertThat(service.rescan(REVIEW, failing.getId())).containsEntry("status", "QUEUED");
            } finally {
                mongo.getDb().drop();
            }
        }
    }
}
