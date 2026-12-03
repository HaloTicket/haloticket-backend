package com.haloticket.event_service.blog.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.haloticket.event_service.shared.risk.RiskScanClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class BlogRiskScanClient {
    private final RiskScanClient client;
    private final String url;

    public BlogRiskScanClient(RiskScanClient client,
            @Value("${blog.risk.scan-url:http://ai-assistant-service:8089/internal/blog-content-scan}") String url) {
        this.client = client;
        this.url = url;
    }

    long leaseSeconds() {
        return client.leaseSeconds();
    }

    public JsonNode scan(String input) {
        return client.scan(url, input);
    }
}
