package com.haloticket.event_service.blog.controller;

import com.haloticket.event_service.blog.dto.BlogDtos.ApiResponse;
import com.haloticket.event_service.blog.service.BlogException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.Map;

/** Khung phản hồi lỗi chuẩn {status, message, data:{code,detail?}} chỉ áp dụng cho các controller Blog; không ảnh hưởng controller khác. */
@RestControllerAdvice(assignableTypes = {
        BlogPublicController.class,
        OrganizerBlogController.class,
        AdminBlogController.class,
        BlogMediaController.class
})
public class BlogExceptionHandler {

    @ExceptionHandler(BlogException.class)
    ResponseEntity<ApiResponse<Map<String, String>>> blog(BlogException e) {
        return body((HttpStatus) HttpStatus.valueOf(e.getStatusCode().value()), e.getCode(), e.getDetail());
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<ApiResponse<Map<String, String>>> uploadTooLarge(MaxUploadSizeExceededException e) {
        return body(HttpStatus.PAYLOAD_TOO_LARGE, "BLOG_MEDIA_TOO_LARGE", "kích thước tệp vượt quá giới hạn cho phép");
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<ApiResponse<Map<String, String>>> status(ResponseStatusException e) {
        return body(HttpStatus.valueOf(e.getStatusCode().value()), e.getReason() == null ? e.getStatusCode().toString() : e.getReason(), null);
    }

    @ExceptionHandler({ObjectOptimisticLockingFailureException.class, PessimisticLockingFailureException.class})
    ResponseEntity<ApiResponse<Map<String, String>>> concurrent(Exception e) {
        return body(HttpStatus.CONFLICT, "BLOG_CONCURRENT_UPDATE", "the post was changed by another request; reload and retry");
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<ApiResponse<Map<String, String>>> integrity(DataIntegrityViolationException e) {
        return body(HttpStatus.CONFLICT, "BLOG_CONFLICT", "the change conflicts with existing data");
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class, MissingRequestHeaderException.class})
    ResponseEntity<ApiResponse<Map<String, String>>> badRequest(Exception e) {
        return body(HttpStatus.BAD_REQUEST, "BLOG_BAD_REQUEST", "the request is malformed");
    }

    private static ResponseEntity<ApiResponse<Map<String, String>>> body(HttpStatus status, String code, String detail) {
        Map<String, String> data = new LinkedHashMap<>();
        data.put("code", code);
        if (detail != null) data.put("detail", detail);
        return ResponseEntity.status(status).body(new ApiResponse<>(status.value(), detail != null ? detail : code, data));
    }
}
