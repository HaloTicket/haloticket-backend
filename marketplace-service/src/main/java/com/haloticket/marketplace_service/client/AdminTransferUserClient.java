package com.haloticket.marketplace_service.client;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.List;

@FeignClient(name = "user-service", contextId = "adminTransferUsers", path = "/api/users")
public interface AdminTransferUserClient {
    @GetMapping("/admin/transfer-subjects")
    Users users(@RequestHeader("Authorization") String token, @RequestParam("query") String query,
                @RequestParam("page") int page, @RequestParam("size") int size);

    record Users(List<String> content, boolean last) {}

    @GetMapping("/by-keycloak-id")
    UserServiceClient.PublicUser user(@RequestHeader("Authorization") String token, @RequestParam("id") String subject);
}
