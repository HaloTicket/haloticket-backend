package com.haloticket.event_service.blog.controller;

import com.haloticket.event_service.blog.dto.BlogDtos.*;
import com.haloticket.event_service.blog.service.BlogPublicService;
import com.haloticket.event_service.blog.service.BlogViewService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * API đọc Blog công khai (không cần đăng nhập). Mọi phản hồi dùng khung chuẩn {@code {status, message, data}}.
 * Chỉ phục vụ phiên bản đang xuất bản của bài viết {@code PUBLISHED}; hỗ trợ ghi nhận lượt đọc có chống trùng lặp.
 */
@RestController
@RequestMapping("/api/blog")
@RequiredArgsConstructor
public class BlogPublicController {
    private final BlogPublicService service;
    private final BlogViewService viewService;

    @GetMapping("/categories")
    public ResponseEntity<ApiResponse<List<Term>>> categories() {
        return ResponseEntity.ok(ApiResponse.ok(service.categories()));
    }

    @GetMapping("/tags")
    public ResponseEntity<ApiResponse<List<Term>>> tags() {
        return ResponseEntity.ok(ApiResponse.ok(service.tags()));
    }

    /** {@code page} bắt đầu từ 0, {@code size} mặc định 12 (tối đa 50), {@code sort} nhận latest, oldest hoặc popular. */
    @GetMapping("/posts")
    public ResponseEntity<ApiResponse<PostList>> posts(@RequestParam(required = false) String q,
                                                       @RequestParam(required = false) String category,
                                                       @RequestParam(required = false) String tag,
                                                       @RequestParam(defaultValue = "latest") String sort,
                                                       @RequestParam(defaultValue = "0") int page,
                                                       @RequestParam(defaultValue = "12") int size) {
        return ResponseEntity.ok(ApiResponse.ok(service.list(q, category, tag, sort, page, size)));
    }

    @GetMapping("/posts/{slug}")
    public ResponseEntity<ApiResponse<PostDetail>> post(@PathVariable String slug) {
        return ResponseEntity.ok(ApiResponse.ok(service.detail(slug)));
    }

    /**
     * Ghi nhận lượt xem cho bài viết công khai; loại trừ preview và chống trùng lặp theo userId chuẩn hoặc cookie ẩn danh.
     */
    @PostMapping("/posts/{slug}/views")
    public ResponseEntity<ApiResponse<ViewRecordResponse>> recordView(
            @PathVariable String slug,
            @RequestParam(defaultValue = "false") boolean preview,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request,
            HttpServletResponse response) {
        return ResponseEntity.ok(ApiResponse.ok(viewService.recordView(slug, preview, authorization, request, response)));
    }
}
