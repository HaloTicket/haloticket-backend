package com.haloticket.user_service.controller;

import com.haloticket.user_service.dto.request.AdminUserCreateRequest;
import com.haloticket.user_service.dto.request.AdminUserProfileUpdateRequest;
import com.haloticket.user_service.dto.response.AdminAuditItem;
import com.haloticket.user_service.dto.response.AdminUserDetailResponse;
import com.haloticket.user_service.dto.response.AdminUserListItem;
import com.haloticket.user_service.dto.response.AdminUserStatsResponse;
import com.haloticket.user_service.enums.Role;
import com.haloticket.user_service.enums.UserStatus;
import com.haloticket.user_service.service.AdminUserManagementService;
import com.haloticket.user_service.service.UserService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.Locale;
import java.util.Set;

/** API quản trị người dùng ({@code /api/users/admin}), chỉ vai trò ADMIN được gọi: danh sách, thống kê, nhật ký, chi tiết, tạo tài khoản, đổi trạng thái và vai trò. */
@RestController
@RequestMapping("/api/users/admin")
@PreAuthorize("hasRole('ADMIN')")
@RequiredArgsConstructor
public class AdminUserController {

    private final UserService userService;
    private final AdminUserManagementService management;

    /**
     * Danh sách người dùng có lọc và phân trang. Trang đánh số từ 1; sắp xếp mặc định theo ngày tạo mới nhất,
     * Khoảng ngày tính theo ngày lưu trong createdAt và bao gồm cả hai đầu mốc.
     *
     * @param query từ khóa tìm kiếm
     * @param status lọc theo trạng thái ({@code ALL} là tất cả)
     * @param ekycStatus lọc theo trạng thái eKYC
     * @param role lọc theo vai trò
     * @param fromDate ngày tham gia sớm nhất
     * @param toDate ngày tham gia muộn nhất
     * @param sort kiểu sắp xếp
     * @param page số trang, bắt đầu từ 1
     * @param size số dòng mỗi trang
     * @return trang người dùng
     */
    @GetMapping
    public ResponseEntity<Page<AdminUserListItem>> getUsers(
            @RequestParam(defaultValue = "") String query,
            @RequestParam(defaultValue = "ALL") String status,
            @RequestParam(defaultValue = "ALL") String ekycStatus,
            @RequestParam(defaultValue = "ALL") String role,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate fromDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate toDate,
            @RequestParam(defaultValue = "newest") String sort,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int size
    ) {
        if (fromDate != null && toDate != null && fromDate.isAfter(toDate)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid join date range");
        }
        Sort sortOrder = switch (sort.toLowerCase(Locale.ROOT)) {
            case "oldest" -> Sort.by(Sort.Direction.ASC, "createdAt");
            case "name" -> Sort.by(Sort.Direction.ASC, "fullName");
            case "name-desc" -> Sort.by(Sort.Direction.DESC, "fullName");
            case "status" -> Sort.by(Sort.Direction.ASC, "status");
            case "status-desc" -> Sort.by(Sort.Direction.DESC, "status");
            default -> Sort.by(Sort.Direction.DESC, "createdAt");
        };

        PageRequest pageRequest = PageRequest.of(Math.max(0, page - 1), size, sortOrder.and(Sort.by("id")));
        return ResponseEntity.ok(userService.getAdminUsers(query, status, ekycStatus, role, fromDate, toDate, pageRequest));
    }

    /** Số lượng người dùng theo vai trò và trạng thái, để trang chỉ cần một yêu cầu thay vì một yêu cầu danh sách cho mỗi vai trò. */
    @GetMapping("/transfer-subjects")
    public Page<String> findTransferSubjects(@RequestParam String query,
                                            @RequestParam(defaultValue = "1") int page,
                                            @RequestParam(defaultValue = "100") int size) {
        return management.findTransferSubjects(query, PageRequest.of(Math.max(1, page) - 1,
                Math.clamp(size, 1, 100)));
    }

    @GetMapping("/stats")
    public ResponseEntity<AdminUserStatsResponse> stats() {
        return ResponseEntity.ok(management.stats());
    }

    /** Nhật ký quản trị: ai đã đổi tài khoản nào và đổi gì, mới nhất trước; kích thước trang giữ trong khoảng 1 đến 100. */
    @GetMapping("/audit")
    public ResponseEntity<Page<AdminAuditItem>> audit(@RequestParam(defaultValue = "1") int page,
                                                      @RequestParam(defaultValue = "20") int size) {
        PageRequest pageRequest = PageRequest.of(Math.max(0, page - 1), Math.min(Math.max(size, 1), 100),
                Sort.by(Sort.Direction.DESC, "createdAt"));
        return ResponseEntity.ok(management.auditLog(pageRequest));
    }

    /** Chi tiết một người dùng theo mã. */
    @GetMapping("/{id}")
    public ResponseEntity<AdminUserDetailResponse> getUserDetail(@PathVariable String id) {
        return ResponseEntity.ok(userService.getAdminUserDetail(id));
    }

    /**
     * Mở tài khoản cho người khác; người đó tự đặt mật khẩu qua luồng quên mật khẩu.
     *
     * @param admin JWT của quản trị viên thực hiện
     * @param request thông tin tài khoản mới
     * @return tài khoản vừa tạo với mã 201
     */
    @PostMapping
    public ResponseEntity<AdminUserListItem> createUser(@AuthenticationPrincipal Jwt admin,
                                                        @RequestBody AdminUserCreateRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(management.createUser(admin, request));
    }

    /** Cập nhật hồ sơ, vai trò và trạng thái của tài khoản trong cùng một thao tác. */
    @PatchMapping("/{id}/profile")
    public ResponseEntity<Void> updateProfile(@AuthenticationPrincipal Jwt admin, @PathVariable String id,
                                              @RequestBody AdminUserProfileUpdateRequest request) {
        management.updateProfile(admin, id, request);
        return ResponseEntity.noContent().build();
    }

    /**
     * Đổi trạng thái tài khoản.
     *
     * @param admin JWT của quản trị viên thực hiện
     * @param id mã người dùng
     * @param status trạng thái mới
     * @param reason lý do (không bắt buộc)
     */
    @PutMapping("/{id}/status")
    public ResponseEntity<Void> updateUserStatus(@AuthenticationPrincipal Jwt admin, @PathVariable String id,
                                                 @RequestParam UserStatus status,
                                                 @RequestParam(required = false) String reason) {
        management.updateStatus(admin, id, status, reason);
        return ResponseEntity.ok().build();
    }

    /**
     * Thay tập vai trò của người dùng.
     *
     * @param admin JWT của quản trị viên thực hiện
     * @param id mã người dùng
     * @param roles tập vai trò mới
     */
    @PutMapping("/{id}/roles")
    public ResponseEntity<Void> updateUserRoles(@AuthenticationPrincipal Jwt admin, @PathVariable String id,
                                                @RequestBody Set<Role> roles) {
        management.updateRoles(admin, id, roles);
        return ResponseEntity.ok().build();
    }
}
