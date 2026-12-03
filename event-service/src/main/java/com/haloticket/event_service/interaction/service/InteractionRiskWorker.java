package com.haloticket.event_service.interaction.service;

import com.haloticket.event_service.interaction.model.InteractionModel.ReportTargetType;
import com.haloticket.event_service.shared.risk.RiskScanClient;
import com.haloticket.event_service.shared.risk.RiskScanClient.ScanFailure;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

import static com.haloticket.event_service.shared.risk.RiskScanClient.JSON;

@Component
@RequiredArgsConstructor
@Slf4j
public class InteractionRiskWorker {
    private final InteractionRiskService risks;
    private final RiskScanClient scanner;

    @Value("${interaction.risk.scan-url:http://ai-assistant-service:8089/internal/interaction-content-scan}")
    private String url = "http://ai-assistant-service:8089/internal/interaction-content-scan";
    @Value("${interaction.risk.worker-enabled:true}")
    private boolean enabled;

    @Bean(defaultCandidate = false)
    public static ThreadPoolTaskScheduler interactionRiskScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("interaction-risk-");
        return scheduler;
    }

    @Scheduled(scheduler = "interactionRiskScheduler", fixedDelayString = "${interaction.risk.poll-ms:2000}",
            initialDelayString = "${interaction.risk.poll-ms:2000}")
    public void poll() {
        if (enabled) runOne();
    }

    public void runOne() {
        for (ReportTargetType type : ReportTargetType.values()) {
            var claim = risks.claim(type, scanner.leaseSeconds());
            if (claim == null) continue;
            if (!risks.hasAttempts(claim)) {
                risks.fail(claim, "SCAN_LEASE_EXPIRED", false);
                continue;
            }
            try {
                String body = JSON.createObjectNode().put("content", claim.content())
                        .put("hasMedia", claim.hasMedia()).toString();
                risks.complete(claim, scanner.scan(url, body));
            } catch (ScanFailure failure) {
                risks.fail(claim, failure.getMessage(), failure.retryable());
            } catch (RuntimeException failure) {
                log.warn("Interaction scan failed for {} {} ({})", type, claim.targetId(), failure.getClass().getSimpleName());
                risks.fail(claim, "SCAN_UNAVAILABLE", true);
            }
        }
    }
}
