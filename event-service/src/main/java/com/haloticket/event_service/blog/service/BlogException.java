package com.haloticket.event_service.blog.service;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Lỗi nghiệp vụ của module Blog: mã HTTP, mã lỗi ổn định và mô tả tùy chọn. */
public class BlogException extends ResponseStatusException {
    private final String code;
    private final String detail;

    public BlogException(HttpStatus status, String code, String detail) {
        super(status, code);
        this.code = code;
        this.detail = detail;
    }

    public BlogException(HttpStatus status, String code) {
        this(status, code, null);
    }

    public String getCode() {
        return code;
    }

    public String getDetail() {
        return detail;
    }
}
