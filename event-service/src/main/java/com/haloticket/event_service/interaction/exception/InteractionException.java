package com.haloticket.event_service.interaction.exception;

import org.springframework.http.HttpStatus;

/** Ngoại lệ nghiệp vụ mang mã lỗi chuẩn cho Interaction Module. */
public class InteractionException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    public InteractionException(HttpStatus status, String code) {
        super(code);
        this.status = status;
        this.code = code;
    }

    public InteractionException(HttpStatus status, String code, String message) {
        super(message == null || message.isBlank() ? code : message);
        this.status = status;
        this.code = code;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getCode() {
        return code;
    }
}
