package com.haloticket.user_service.service.impl;

import com.haloticket.user_service.dto.response.EkycOrganizerEligibilityResponse;
import com.haloticket.user_service.dto.response.EkycSessionResponse;
import com.haloticket.user_service.dto.response.EkycStatusResponse;
import com.haloticket.user_service.entity.EkycAttempt;
import com.haloticket.user_service.entity.EkycProfile;
import com.haloticket.user_service.entity.User;
import com.haloticket.user_service.enums.EkycAttemptStatus;
import com.haloticket.user_service.enums.EkycVerificationStatus;
import com.haloticket.user_service.enums.UserStatus;
import com.haloticket.user_service.repository.EkycAttemptRepository;
import com.haloticket.user_service.repository.EkycProfileRepository;
import com.haloticket.user_service.repository.UserRepository;
import com.haloticket.user_service.service.EkycDecisionPolicy;
import com.haloticket.user_service.service.EkycService;
import com.haloticket.user_service.service.IdentityFingerprint;
import com.haloticket.user_service.service.VnptEkycClient;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.io.IOException;
import java.util.Optional;
import javax.imageio.ImageIO;

/** Cài đặt nghiệp vụ eKYC: quản lý phiên, gọi VNPT xác minh, lưu hồ sơ định danh và cấp vai trò nhà tổ chức khi đạt. */
@Service
public class EkycServiceImpl implements EkycService {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(EkycServiceImpl.class);
    private static final long MAX_IMAGE_SIZE = 10L * 1024 * 1024;

    private final UserRepository userRepository;
    private final EkycAttemptRepository attemptRepository;
    private final EkycProfileRepository profileRepository;
    private final VnptEkycClient vnptClient;
    private final EkycDecisionPolicy decisionPolicy;
    private final IdentityFingerprint identityFingerprint;
    private final Clock clock;

    /** Tạo service với các kho lưu, máy khách VNPT, chính sách quyết định, bộ tạo dấu vân tay giấy tờ và đồng hồ. */
    public EkycServiceImpl(
            UserRepository userRepository,
            EkycAttemptRepository attemptRepository,
            EkycProfileRepository profileRepository,
            VnptEkycClient vnptClient,
            EkycDecisionPolicy decisionPolicy,
            IdentityFingerprint identityFingerprint,
            Clock clock
    ) {
        this.userRepository = userRepository;
        this.attemptRepository = attemptRepository;
        this.profileRepository = profileRepository;
        this.vnptClient = vnptClient;
        this.decisionPolicy = decisionPolicy;
        this.identityFingerprint = identityFingerprint;
        this.clock = clock;
    }

    /**
     * Mở phiên eKYC. Từ chối nếu đã được xác minh, chưa đồng ý điều khoản (phiên bản hiện hành {@code 2026.1}) hoặc khóa idempotency sai
     * định dạng. Trả lại phiên cũ khi trùng khóa idempotency hoặc phiên mới nhất còn hạn; giới hạn 50 lần thử trong 24 giờ.
     * Phiên mới có hiệu lực 15 phút.
     *
     * @throws ResponseStatusException HTTP 400, 404, 403, 409 hoặc 429 theo từng điều kiện kiểm tra
     */
    @Override
    @Transactional
    public EkycSessionResponse startSession(
            String keycloakId,
            boolean consentAccepted,
            String consentVersion,
            String idempotencyKey
    ) {
        User user = requireUserForUpdate(keycloakId);
        if (profileRepository.findByUserId(user.getId())
                .filter(profile -> profile.getStatus() == EkycVerificationStatus.APPROVED)
                .filter(profile -> identityFingerprint.accepts(profile.getDocumentNumberHash()))
                .isPresent()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "EKYC_ALREADY_VERIFIED");
        }
        if (!consentAccepted || !"2026.1".equals(consentVersion)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "CONSENT_REQUIRED");
        }
        if (idempotencyKey == null || !idempotencyKey.matches("[A-Za-z0-9_-]{1,100}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED");
        }
        Optional<EkycAttempt> existing = attemptRepository.findFirstByUserIdAndIdempotencyKey(user.getId(), idempotencyKey);
        if (existing.isPresent()) {
            return toSession(existing.get());
        }

        Optional<EkycAttempt> active = attemptRepository.findFirstByUserIdOrderByCreatedAtDesc(user.getId());
        if (active.isPresent() && active.get().getStatus() == EkycAttemptStatus.CREATED
                && active.get().getExpiresAt().isAfter(clock.instant())) {
            return toSession(active.get());
        }

        if (attemptRepository.countByUserIdAndCreatedAtAfter(user.getId(), clock.instant().minusSeconds(86400)) >= 50) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "EKYC_ATTEMPT_LIMIT");
        }
        EkycAttempt attempt = EkycAttempt.builder()
                .user(user)
                .idempotencyKey(idempotencyKey)
                .consentVersion(consentVersion)
                .status(EkycAttemptStatus.CREATED)
                .createdAt(clock.instant())
                .expiresAt(clock.instant().plusSeconds(15 * 60))
                .build();
        return toSession(attemptRepository.save(attempt));
    }

    /**
     * Suy ra trạng thái eKYC từ hồ sơ; nếu chưa có hồ sơ thì dựa vào lần thử gần nhất (chờ duyệt tay thành {@code PENDING}, thất bại thành
     * {@code REJECTED}); không có gì thì là {@code NOT_STARTED}.
     */
    @Override
    @Transactional(readOnly = true)
    public EkycStatusResponse getStatus(String keycloakId) {
        if (keycloakId == null || keycloakId.isBlank()) {
            return new EkycStatusResponse(EkycVerificationStatus.NOT_STARTED, null, null, null, null, "EKYC_NOT_STARTED");
        }
        return userRepository.findByKeycloakId(keycloakId)
                .map(user -> profileRepository.findByUserId(user.getId())
                        .map(profile -> toStatus(profile, null))
                        .orElseGet(() -> attemptRepository.findFirstByUserIdOrderByCreatedAtDesc(user.getId())
                                .map(this::toAttemptStatus)
                                .orElse(new EkycStatusResponse(EkycVerificationStatus.NOT_STARTED, null, null, null, null, "EKYC_NOT_STARTED"))))
                .orElse(new EkycStatusResponse(EkycVerificationStatus.NOT_STARTED, null, null, null, null, "EKYC_NOT_STARTED"));
    }

    /**
     * Xác minh một phiên: kiểm tra phiên và ảnh, gọi VNPT, áp dụng chính sách quyết định, loại giấy tờ hết hạn hoặc đã dùng cho tài khoản khác,
     * rồi lưu hồ sơ (số giấy tờ được che, chỉ giữ mã băm) để xác minh danh tính. Kết quả bị từ chối được ghi vào lần thử
     * và trả về trong phản hồi, không rollback giao dịch.
     *
     * @throws ResponseStatusException HTTP 404 khi không thấy phiên, 409 khi đã xử lý, 410 khi hết hạn, 400 khi ảnh hoặc đối soát lỗi
     */
    @Override
    @Transactional(noRollbackFor = ResponseStatusException.class)
    public EkycStatusResponse verify(
            String keycloakId,
            String sessionId,
            MultipartFile frontImage,
            MultipartFile backImage,
            MultipartFile faceImage
    ) {
        User user = requireUserForUpdate(keycloakId);
        EkycAttempt attempt = attemptRepository.findById(sessionId)
                .filter(value -> value.getUser().getId().equals(user.getId()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "EKYC_SESSION_NOT_FOUND"));
        if (attempt.getStatus() != EkycAttemptStatus.CREATED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "EKYC_SESSION_ALREADY_PROCESSED");
        }
        if (!attempt.getExpiresAt().isAfter(clock.instant())) {
            attempt.setStatus(EkycAttemptStatus.EXPIRED);
            attemptRepository.save(attempt);
            throw new ResponseStatusException(HttpStatus.GONE, "EKYC_SESSION_EXPIRED");
        }
        validateImage(frontImage, "FRONT_IMAGE_INVALID");
        validateImage(backImage, "BACK_IMAGE_INVALID");
        validateImage(faceImage, "FACE_IMAGE_INVALID");

        identityFingerprint.requireConfigured();

        attempt.setStatus(EkycAttemptStatus.PROCESSING);
        attemptRepository.save(attempt);

        VnptEkycClient.VerificationResult result;
        try {
            vnptClient.requireReady();
            result = vnptClient.verify(frontImage, backImage, faceImage);
        } catch (HttpStatusCodeException ex) {
            String reasonCode = providerRejectionReason(ex);
            log.warn("VNPT verification rejected for user {}: status={}, reason={}", user.getId(), ex.getStatusCode(), reasonCode);
            attempt.setStatus(EkycAttemptStatus.FAILED);
            attempt.setFailureReason(reasonCode);
            attemptRepository.save(attempt);
            return new EkycStatusResponse(EkycVerificationStatus.REJECTED, null, null, null, null, reasonCode);
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (Exception exception) {
            log.warn("VNPT verification encountered an error [{}].", exception.getMessage());
            attempt.setStatus(EkycAttemptStatus.FAILED);
            attempt.setFailureReason("Không thể hoàn tất đối soát giấy tờ từ cổng VNPT.");
            attemptRepository.save(attempt);
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Không thể đối soát giấy tờ. Vui lòng kiểm tra lại ảnh chụp.");
        }

        EkycDecisionPolicy.Decision decision = decisionPolicy.evaluate(result);
        if (!decision.passed()) {
            log.warn("VNPT eKYC decision REJECTED for user {}: reason={}, documentValid={}, docNum={}",
                    user.getId(), decision.reasonCode(), result.documentValid(),
                    result.documentNumber() == null ? "null" : "[present]");
            attempt.setStatus("PROVIDER_RESULT_INVALID".equals(decision.reasonCode())
                    ? EkycAttemptStatus.MANUAL_REVIEW
                    : EkycAttemptStatus.FAILED);
            attempt.setFailureReason(decision.reasonCode());
            attemptRepository.save(attempt);
            return new EkycStatusResponse(
                    attempt.getStatus() == EkycAttemptStatus.MANUAL_REVIEW
                            ? EkycVerificationStatus.PENDING
                            : EkycVerificationStatus.REJECTED,
                    null, null, null, null,
                    decision.reasonCode()
            );
        }

        attempt.setProviderReference(result.providerReference());
        if (Double.isFinite(result.matchScore())) attempt.setMatchScore(result.matchScore());

        if (result.documentExpiresOn() != null && result.documentExpiresOn().isBefore(LocalDate.now(clock))) {
            attempt.setStatus(EkycAttemptStatus.FAILED);
            attempt.setFailureReason("DOCUMENT_EXPIRED");
            attemptRepository.save(attempt);
            return new EkycStatusResponse(EkycVerificationStatus.REJECTED, null, null, null, null, "DOCUMENT_EXPIRED");
        }

        String fingerprint = identityFingerprint.createForAccount(result.documentNumber(), user.getId());
        EkycProfile profile = profileRepository.findByUserId(user.getId()).orElseGet(EkycProfile::new);
        if (profileRepository.existsByDocumentNumberHashAndUserIdNot(fingerprint, user.getId())) {
            attempt.setStatus(EkycAttemptStatus.FAILED);
            attempt.setFailureReason("DUPLICATE_IDENTITY");
            attemptRepository.save(attempt);
            return new EkycStatusResponse(
                    EkycVerificationStatus.REJECTED, null, null, null, null, "DUPLICATE_IDENTITY"
            );
        }

        profile.setUser(user);
        profile.setDocumentType(result.documentType());
        profile.setDocumentNumber(mask(result.documentNumber()));
        profile.setDocumentNumberHash(fingerprint);
        profile.setLegalName(result.legalName().trim());
        user.setFullName(result.legalName().trim());
        if (result.birthDay() != null && !result.birthDay().isBlank()) {
            profile.setBirthDate(result.birthDay().trim());
        }
        if (result.address() != null && !result.address().isBlank()) {
            profile.setAddress(result.address().trim());
            if (profile.getTaxAddress() == null || profile.getTaxAddress().isBlank()) {
                profile.setTaxAddress(result.address().trim());
            }
        }
        profile.setStatus(EkycVerificationStatus.APPROVED);
        profile.setApprovedAt(clock.instant().atZone(ZoneOffset.UTC).toLocalDateTime());
        profile.setDocumentExpiresOn(result.documentExpiresOn());
        profile.setAcceptedAttempt(attempt);
        profile.setIdentityVersion(profile.getIdentityVersion() == null ? 1L : profile.getIdentityVersion() + 1L);
        profile = profileRepository.save(profile);

        attempt.setStatus(EkycAttemptStatus.PASSED);
        attempt.setFailureReason(null);
        attemptRepository.save(attempt);
        userRepository.save(user);
        return toStatus(profile, null);
    }

    /** Đổi mã lỗi IDG của VNPT trong nội dung phản hồi thành mã lý do nội bộ; không nhận ra thì trả về {@code PROVIDER_REJECTED}. */
    private String providerRejectionReason(HttpStatusCodeException exception) {
        String body = exception.getResponseBodyAsString();
        if (body != null) {
            if (body.contains("IDG-00010445")) return "DOCUMENT_TYPE_INVALID";
            if (body.contains("IDG-00010")) return "DOCUMENT_INVALID";
            if (body.contains("IDG-00020")) return "PROVIDER_QUOTA_EXCEEDED";
            if (body.contains("IDG-00030") || body.contains("IDG-00031")) return "DOCUMENT_TYPE_INVALID";
        }
        return "PROVIDER_REJECTED";
    }

    /** Cho biết hồ sơ eKYC của người dùng còn hiệu lực hay không; chưa có hồ sơ hợp lệ thì trả về lý do tương ứng. */
    @Override
    @Transactional(readOnly = true)
    public EkycOrganizerEligibilityResponse getOrganizerEligibility(String keycloakId) {
        if (keycloakId == null || keycloakId.isBlank()) {
            return new EkycOrganizerEligibilityResponse(false, null, null, "EKYC_NOT_STARTED");
        }
        return userRepository.findByKeycloakId(keycloakId)
                .map(user -> profileRepository.findByUserId(user.getId())
                        .filter(this::isVerified)
                        .map(profile -> new EkycOrganizerEligibilityResponse(
                                true, user.getId(), profile.getIdentityVersion(), "ELIGIBLE"
                        ))
                        .orElse(new EkycOrganizerEligibilityResponse(
                                false, user.getId(), null, "EKYC_NOT_STARTED"
                        )))
                .orElse(new EkycOrganizerEligibilityResponse(false, null, null, "USER_NOT_FOUND"));
    }

    /** Tìm người dùng theo id Keycloak, báo HTTP 404 {@code USER_NOT_FOUND} nếu không có. */
    private User requireUser(String keycloakId) {
        return userRepository.findByKeycloakId(keycloakId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "USER_NOT_FOUND"));
    }

    /** Tìm và khóa bản ghi người dùng để cập nhật; báo HTTP 404 nếu không có, HTTP 403 {@code USER_INACTIVE} nếu tài khoản không hoạt động. */
    private User requireUserForUpdate(String keycloakId) {
        User user = userRepository.findForEkycUpdateByKeycloakId(keycloakId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "USER_NOT_FOUND"));
        if (user.getStatus() != UserStatus.ACTIVE) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "USER_INACTIVE");
        }
        return user;
    }

    /** Hồ sơ được coi là đã xác minh khi người dùng đang hoạt động, hồ sơ đã duyệt qua lần thử đạt, có mã băm giấy tờ và giấy tờ chưa hết hạn. */
    private boolean isVerified(EkycProfile profile) {
        return profile.getUser().getStatus() == UserStatus.ACTIVE
                && profile.getStatus() == EkycVerificationStatus.APPROVED
                && profile.getAcceptedAttempt() != null && profile.getAcceptedAttempt().getStatus() == EkycAttemptStatus.PASSED
                && profile.getIdentityVersion() != null && profile.getIdentityVersion() > 0
                && profile.getDocumentNumberHash() != null && profile.getApprovedAt() != null
                && identityFingerprint.accepts(profile.getDocumentNumberHash())
                && profile.getDocumentExpiresOn() != null && !profile.getDocumentExpiresOn().isBefore(LocalDate.now(clock));
    }

    /** Kiểm tra ảnh là JPEG hoặc PNG, không rỗng, không quá 10 MB, đọc được và kích thước từ 100 px trở lên, tối đa 25 triệu điểm ảnh; sai thì báo HTTP 400 với mã {@code reason}. */
    private void validateImage(MultipartFile file, String reason) {
        if (file == null || file.isEmpty() || file.getSize() > MAX_IMAGE_SIZE
                || !("image/jpeg".equals(file.getContentType()) || "image/png".equals(file.getContentType()))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
        }
        try (var stream = ImageIO.createImageInputStream(file.getInputStream())) {
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw new IOException("Unsupported image");
            var reader = readers.next();
            try {
                reader.setInput(stream);
                if (reader.getWidth(0) < 100 || reader.getHeight(0) < 100
                        || (long) reader.getWidth(0) * reader.getHeight(0) > 25_000_000) {
                    throw new IOException("Invalid image dimensions");
                }
            } finally { reader.dispose(); }
        } catch (IOException | RuntimeException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
        }
    }

    /** Che số giấy tờ, chỉ giữ tối đa 4 ký tự cuối. */
    private String mask(String number) {
        String normalized = number.replaceAll("\\s+", "");
        int visible = Math.min(4, normalized.length());
        return "*".repeat(Math.max(0, normalized.length() - visible)) + normalized.substring(normalized.length() - visible);
    }

    /** Đổi lần thử sang phản hồi phiên. */
    private EkycSessionResponse toSession(EkycAttempt attempt) {
        return new EkycSessionResponse(attempt.getId(), attempt.getStatus(), attempt.getExpiresAt());
    }

    private EkycStatusResponse toAttemptStatus(EkycAttempt attempt) {
        if (identityFingerprint.isLocalTestEnabled() && "DUPLICATE_IDENTITY".equals(attempt.getFailureReason())) {
            return new EkycStatusResponse(EkycVerificationStatus.NOT_STARTED, null, null, null, null, "EKYC_NOT_STARTED");
        }
        EkycVerificationStatus status = switch (attempt.getStatus()) {
            case MANUAL_REVIEW -> EkycVerificationStatus.PENDING;
            case FAILED -> EkycVerificationStatus.REJECTED;
            default -> EkycVerificationStatus.NOT_STARTED;
        };
        return new EkycStatusResponse(status, null, null, null, null, attempt.getFailureReason());
    }

    /** Đổi hồ sơ sang phản hồi trạng thái; hồ sơ đã duyệt nhưng không còn hợp lệ được báo là {@code REQUIRES_UPDATE}, địa chỉ thiếu thì lấy địa chỉ thuế. */
    private EkycStatusResponse toStatus(EkycProfile profile, String reason) {
        Instant verifiedAt = profile.getApprovedAt() == null
                ? null
                : profile.getApprovedAt().toInstant(ZoneOffset.UTC);
        String address = profile.getAddress() != null && !profile.getAddress().isBlank()
                ? profile.getAddress()
                : profile.getTaxAddress();
        return new EkycStatusResponse(
                profile.getStatus() == EkycVerificationStatus.APPROVED && !isVerified(profile)
                        ? EkycVerificationStatus.REQUIRES_UPDATE : profile.getStatus(),
                profile.getLegalName(),
                profile.getDocumentNumber(),
                verifiedAt,
                profile.getIdentityVersion(),
                reason,
                profile.getBirthDate(),
                address,
                profile.getDocumentExpiresOn()
        );
    }

}
