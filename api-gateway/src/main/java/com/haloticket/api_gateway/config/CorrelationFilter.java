package com.haloticket.api_gateway.config;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/** Truyền mã tương quan có giới hạn độ dài và ghi nhật ký định tuyến đã lược bỏ nội dung yêu cầu và URL gốc. */
@Component
public class CorrelationFilter implements GlobalFilter, Ordered {
    private static final Logger LOG = LoggerFactory.getLogger(CorrelationFilter.class);
    private static final Pattern ID = Pattern.compile("[a-zA-Z0-9_-]{8,64}");
    private static final String HEADER = "X-Correlation-ID";
    private final ObjectMapper json;

    public CorrelationFilter(ObjectMapper json) {
        this.json = json;
    }

    @Override
    public int getOrder() {
        return -5;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String provided = exchange.getRequest().getHeaders().getFirst(HEADER);
        String correlation = provided != null && ID.matcher(provided).matches()
                ? provided : UUID.randomUUID().toString();
        String requestId = UUID.randomUUID().toString();
        long started = System.nanoTime();
        var request = exchange.getRequest().mutate().headers(headers -> {
            headers.set(HEADER, correlation);
            headers.set("X-Request-ID", requestId);
        }).build();
        var forwarded = exchange.mutate().request(request).build();
        exchange.getResponse().beforeCommit(() -> {
            exchange.getResponse().getHeaders().set(HEADER, correlation);
            return Mono.empty();
        });
        return chain.filter(forwarded).doFinally(signal -> {
            Route route = forwarded.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
            HttpStatusCode response = exchange.getResponse().getStatusCode();
            int status = response == null ? 0 : response.value();
            String level = status >= 500 ? "ERROR" : status >= 400 ? "WARN" : "INFO";
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("timestamp", Instant.now().toString());
            fields.put("service", "api-gateway");
            fields.put("level", level);
            fields.put("message", "Routed HTTP request");
            fields.put("httpMethod", request.getMethod().name());
            fields.put("endpoint", route == null ? null : route.getId());
            fields.put("statusCode", status == 0 ? null : status);
            fields.put("durationMs", (System.nanoTime() - started) / 1_000_000);
            fields.put("correlationId", correlation);
            fields.put("requestId", requestId);
            try {
                String event = json.writeValueAsString(fields);
                if (status >= 500) {
                    LOG.error("{}", event);
                } else if (status >= 400) {
                    LOG.warn("{}", event);
                } else {
                    LOG.info("{}", event);
                }
            } catch (JsonProcessingException failure) {
                LOG.debug("Monitoring event could not be serialized");
            }
        });
    }
}
