package com.haloticket.payment_service.service;

import com.haloticket.payment_service.client.CassoClient;
import com.haloticket.payment_service.client.UserServiceClient;
import com.haloticket.payment_service.entity.OrganizerPayoutAccount;
import com.haloticket.payment_service.enums.PayoutAccountVerificationStatus;
import com.haloticket.payment_service.repository.OrganizerPayoutAccountRepository;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.web.server.ResponseStatusException;
import java.text.Normalizer;
import java.time.LocalDateTime;
import java.util.*;
import static org.springframework.http.HttpStatus.*;

@Service
@RequiredArgsConstructor
@Slf4j
public class CassoVerification {
    private final UserServiceClient users;
    private final OrganizerPayoutAccountRepository accounts;
    private final CassoClient client;
    private final TransactionOperations transactions;
    private final EntityManager entityManager;
    private final Map<String, Long> cooldowns = new HashMap<>();
    private static final Map<String, Integer> BANKS = Map.of(
            "VIETCOMBANK",970436, "TECHCOMBANK",970407, "MBBANK",970422, "BIDV",970418,
            "VIETINBANK",970415, "ACB",970416, "VPBANK",970432);

    static Integer bankBin(String bank) {
        return BANKS.get(normalize(bank));
    }

    private static String normalize(String value) {
        return Normalizer.normalize(Objects.toString(value, ""), Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "").toUpperCase(Locale.ROOT).replace('Đ', 'D')
                .replaceAll("(?U)\\s+", " ").trim();
    }

    private synchronized void reserveLookup(String owner) {
        long now = System.currentTimeMillis();
        cooldowns.values().removeIf(end -> end <= now);
        if (cooldowns.containsKey(owner) || cooldowns.size() >= 60)
            throw new ResponseStatusException(TOO_MANY_REQUESTS, "Vui lòng đợi 30 giây trước khi tra cứu lại.");
        cooldowns.put(owner, now + 30_000);
    }

    private record Snapshot(String id, Long version, String holder, String number, String bank, String type, Long identity) {
        static Snapshot from(OrganizerPayoutAccount a) {
            return new Snapshot(a.getId(), a.getAccountVersion(), a.getAccountHolder(), a.getAccountNumber(),
                    a.getBankName(), a.getBusinessType(), a.getIdentityVersion());
        }
    }

    public void verify(String auth) {
        var eligibility = users.getOrganizerEligibility(auth);
        if (eligibility == null || !eligibility.eligible() || eligibility.userId() == null || eligibility.identityVersion() == null)
            throw new ResponseStatusException(CONFLICT, "Vui lòng hoàn tất xác thực CCCD trước khi xác minh ngân hàng.");
        String owner = eligibility.userId();
        var account = accounts.findByOrganizerUserId(owner).orElseThrow(() ->
                new ResponseStatusException(CONFLICT, "Vui lòng lưu tài khoản nhận tiền trước khi xác minh."));
        var saved = Snapshot.from(account);
        if (!"individual".equalsIgnoreCase(saved.type()))
            throw new ResponseStatusException(CONFLICT, "Casso chỉ đối chiếu tài khoản cá nhân ở bước này.");
        var identity = users.getIdentity(auth);
        if (identity == null || !"APPROVED".equals(identity.status()) || !eligibility.identityVersion().equals(identity.identityVersion()))
            throw new ResponseStatusException(CONFLICT, "Thông tin CCCD đã thay đổi. Vui lòng tải lại.");
        String name = normalize(identity.legalName());
        if (name.isBlank() || !name.equals(normalize(saved.holder())))
            throw new ResponseStatusException(CONFLICT, "Tên chủ tài khoản đã lưu không khớp họ tên trên CCCD.");
        Integer bin = bankBin(saved.bank());
        if (bin == null || saved.number() == null || !saved.number().matches("[0-9]{6,19}"))
            throw new ResponseStatusException(BAD_REQUEST, "Ngân hàng chưa hỗ trợ hoặc số tài khoản không hợp lệ.");
        if (Boolean.TRUE.equals(account.getIsVerified()) && Objects.toString(account.getVerificationReference(), "").startsWith("CASSO:")
                && eligibility.identityVersion().equals(saved.identity())) return;

        reserveLookup(owner);
        String reference = "CASSO:" + UUID.randomUUID();
        if (!name.equals(normalize(client.lookup(bin, saved.number())))) {
            log.info("Casso verification {} mismatch", reference);
            throw new ResponseStatusException(CONFLICT, "Tên do ngân hàng trả về không khớp với CCCD.");
        }
        if (!eligibility.equals(users.getOrganizerEligibility(auth)))
            throw new ResponseStatusException(CONFLICT, "Thông tin CCCD đã thay đổi. Hãy xác minh lại.");
        transactions.executeWithoutResult(tx -> {
            var current = accounts.findForUpdate(owner).orElseThrow(() ->
                    new ResponseStatusException(CONFLICT, "Tài khoản không còn liên kết."));
            // Discard any pre-lookup state retained by the request's persistence context.
            entityManager.refresh(current);
            if (!saved.equals(Snapshot.from(current)))
                throw new ResponseStatusException(CONFLICT, "Tài khoản đã thay đổi. Vui lòng xác minh lại.");
            current.setIdentityVersion(eligibility.identityVersion());
            current.setVerificationStatus(PayoutAccountVerificationStatus.VERIFIED);
            current.setVerificationReference(reference);
            current.setIsVerified(true);
            current.setVerifiedBy("CASSO_PAYKIT");
            current.setVerifiedAt(LocalDateTime.now());
            accounts.save(current);
        });
        log.info("Casso verification {} matched", reference);
    }
}
