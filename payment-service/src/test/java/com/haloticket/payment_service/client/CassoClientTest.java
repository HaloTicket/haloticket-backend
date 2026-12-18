package com.haloticket.payment_service.client;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class CassoClientTest {
    private final RestClient.Builder builder = RestClient.builder().baseUrl("https://openapi.casso.vn");
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final CassoClient client = new CassoClient("test-id", "test-secret", builder.build());

    private void token() {
        server.expect(requestTo("https://openapi.casso.vn/oauth/token"))
                .andExpect(content().json("""
                        {"app_id":"test-id","app_secret":"test-secret"}
                        """))
                .andRespond(withSuccess("""
                        {"access_token":"test-bearer","expires_in":3600}
                        """, MediaType.APPLICATION_JSON));
    }

    @Test void sendsBinAndPreservesLeadingZero() {
        token();
        server.expect(requestTo("https://openapi.casso.vn/paykit/v1/lookup"))
                .andExpect(header("Authorization", "Bearer test-bearer"))
                .andExpect(content().json("""
                        {"bin":970415,"accountNumber":"0123456789"}
                        """))
                .andRespond(withSuccess("""
                        {"code":"00","data":{"accountName":"DANG VAN AN"}}
                        """, MediaType.APPLICATION_JSON));
        assertThat(client.lookup(970415, "0123456789")).isEqualTo("DANG VAN AN");
        server.verify();
    }

    @Test void missingCredentialsDoNotCallProvider() {
        assertThatThrownBy(() -> new CassoClient("", "", builder.build()).lookup(970415,"0123456789"))
                .hasMessageContaining("503");
        server.verify();
    }

    @Test void quotaAndInvalidAccountAreNotSuccess() {
        token();
        server.expect(requestTo("https://openapi.casso.vn/paykit/v1/lookup"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        server.expect(requestTo("https://openapi.casso.vn/paykit/v1/lookup"))
                .andRespond(withSuccess("""
                        {"code":"42","data":{"accountName":"DANG VAN AN"}}
                        """, MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.lookup(970415, "0123456789")).hasMessageContaining("429");
        assertThatThrownBy(() -> client.lookup(970415, "0123456789")).hasMessageContaining("không tồn tại");
        server.verify();
    }
}
