package com.haloticket.event_service.interaction.exception;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.Map;

/** Chuẩn hóa lỗi JSON {code, message, status} cho các controller thuộc Interaction Module. */
@RestControllerAdvice(basePackages = "com.haloticket.event_service.interaction.controller")
public class InteractionExceptionHandler {

    @ExceptionHandler(InteractionException.class)
    public ResponseEntity<Map<String, Object>> handleInteraction(InteractionException ex) {
        return build(ex.getStatus(), ex.getCode(), ex.getMessage());
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> handleStatus(ResponseStatusException ex) {
        HttpStatus status = HttpStatus.valueOf(ex.getStatusCode().value());
        String code = ex.getReason() != null ? ex.getReason() : status.name();
        return build(status, code, code);
    }

    @ExceptionHandler(DuplicateKeyException.class)
    public ResponseEntity<Map<String, Object>> handleDuplicate(DuplicateKeyException ex) {
        return build(HttpStatus.CONFLICT, "DUPLICATE_INTERACTION", "Duplicate record");
    }

    @ExceptionHandler({
            HttpMessageNotReadableException.class,
            MethodArgumentTypeMismatchException.class,
            MissingRequestHeaderException.class
    })
    public ResponseEntity<Map<String, Object>> handleBadRequest(Exception ex) {
        if (ex instanceof MissingRequestHeaderException headerEx
                && "Authorization".equalsIgnoreCase(headerEx.getHeaderName())) {
            return build(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Missing Authorization header");
        }
        return build(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "Invalid request");
    }

    private static ResponseEntity<Map<String, Object>> build(HttpStatus status, String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("status", status.value());
        return ResponseEntity.status(status).body(body);
    }
}
