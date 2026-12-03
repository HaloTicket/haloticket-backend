package com.haloticket.event_service.blog.service;

import com.haloticket.event_service.blog.repository.BlogRiskRepository;
import com.haloticket.event_service.blog.service.BlogRiskScanClient.ScanFailure;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

import java.time.Instant;

@Component
@RequiredArgsConstructor
@Slf4j
public class BlogRiskWorker {
    private final BlogRiskRepository risks;
    private final BlogRiskService jobs;
    private final BlogRiskScanClient scanner;

    @Value("${blog.risk.worker-enabled:true}")
    private boolean enabled;

    @Bean(defaultCandidate = false)
    public static ThreadPoolTaskScheduler blogRiskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("blog-risk-");
        return scheduler;
    }

    @Scheduled(scheduler = "blogRiskScheduler", fixedDelayString = "${blog.risk.poll-ms:2000}",
            initialDelayString = "${blog.risk.poll-ms:2000}")
    public void poll() {
        if (enabled) runOne();
    }

    public void runOne() {
        for (var due : risks.findDue(Instant.now(), PageRequest.of(0, 8))) {
            var claim = jobs.claim(due.getPostId(), due.getRevisionId(), scanner.leaseSeconds());
            if (claim == null) continue;

            BlogRiskService.Result result;
            try {
                result = BlogRiskService.Result.parse(scanner.scan(claim.input()));
            } catch (ScanFailure ex) {
                jobs.fail(claim, ex.getMessage(), ex.retryable());
                return;
            } catch (RuntimeException ex) {
                log.warn("Unexpected Blog scanner error for revision {} ({})", claim.revisionId(), ex.getClass().getSimpleName());
                jobs.fail(claim, "SCAN_UNAVAILABLE", true);
                return;
            }
            jobs.complete(claim, result);
            return;
        }
    }
}
