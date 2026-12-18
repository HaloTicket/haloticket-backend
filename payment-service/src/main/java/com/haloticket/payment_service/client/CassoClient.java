package com.haloticket.payment_service.client;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;
import java.time.Instant;
import java.util.Map;
import static org.springframework.http.HttpStatus.*;

@Component
public class CassoClient {
    private final RestClient http;
    private final String appId;
    private final String secret;
    private String token;
    private Instant expires = Instant.EPOCH;

    @org.springframework.beans.factory.annotation.Autowired
    public CassoClient(@Value("${CASSO_APP_ID:}") String appId, @Value("${CASSO_APP_SECRET:}") String secret) {
        this(appId, secret, createClient());
    }

    CassoClient(String appId, String secret, RestClient http) {
        this.appId = appId;
        this.secret = secret;
        this.http = http;
    }

    private static RestClient createClient() {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2500);
        factory.setReadTimeout(4000);
        return RestClient.builder().baseUrl("https://openapi.casso.vn").requestFactory(factory).build();
    }

    private synchronized String accessToken() {
        if (appId.isBlank() || secret.isBlank())
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "HaloTicket chưa cấu hình khóa Casso. Vui lòng liên hệ quản trị viên.");
        if (Instant.now().isBefore(expires)) return token;
        var result = http.post().uri("/oauth/token").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("app_id", appId, "app_secret", secret)).retrieve().body(Map.class);
        if (result == null || !(result.get("access_token") instanceof String value) || value.isBlank())
            throw new ResponseStatusException(BAD_GATEWAY, "Casso chưa cấp quyền truy cập.");
        token = value;
        long seconds = result.get("expires_in") instanceof Number ttl ? ttl.longValue() : 0;
        expires = Instant.now().plusSeconds(Math.max(0, Math.min(seconds, 3600) - 30));
        return value;
    }

    public String lookup(int bin, String number) {
        try {
            String bearer = accessToken();
            var result = http.post().uri("/paykit/v1/lookup").headers(h -> h.setBearerAuth(bearer))
                    .contentType(MediaType.APPLICATION_JSON).body(Map.of("bin", bin, "accountNumber", number))
                    .retrieve().body(Map.class);
            if (result != null && "42".equals(result.get("code")))
                throw new ResponseStatusException(BAD_REQUEST, "Số tài khoản không hợp lệ hoặc không tồn tại.");
            if (result == null || !"00".equals(result.get("code")) || !(result.get("data") instanceof Map<?, ?> data)
                    || !(data.get("accountName") instanceof String name) || name.isBlank())
                throw new ResponseStatusException(BAD_GATEWAY, "Casso chưa trả về tên chủ tài khoản hợp lệ. Vui lòng thử lại.");
            return name;
        } catch (RestClientResponseException ex) {
            int status = ex.getStatusCode().value();
            if (status == 429) throw new ResponseStatusException(TOO_MANY_REQUESTS, "Casso đã hết lượt tra cứu. Vui lòng thử lại sau.");
            if (status == 401 || status == 403) {
                synchronized (this) { expires = Instant.EPOCH; }
                throw new ResponseStatusException(SERVICE_UNAVAILABLE, "Ứng dụng chưa được Casso cấp quyền tra cứu. Vui lòng liên hệ quản trị viên.");
            }
            throw new ResponseStatusException(BAD_GATEWAY, "Casso từ chối tra cứu. Vui lòng kiểm tra thông tin và thử lại.");
        } catch (RestClientException ex) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "Chưa kết nối được với Casso. Vui lòng thử lại sau.");
        }
    }
}
