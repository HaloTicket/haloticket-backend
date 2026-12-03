package com.haloticket.event_service.transfer.repository;

import com.haloticket.event_service.transfer.entity.PlatformTransferPolicy;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.math.BigDecimal;
import java.util.Set;

public interface PlatformTransferPolicyRepository extends JpaRepository<PlatformTransferPolicy, Integer> {
    @Modifying
    @Query(value = """
            insert into platform_transfer_policy (id, version, resale_enabled, min_resale_percent,
                max_resale_percent, max_service_fee_percent, gift_enabled, require_gift_ekyc, max_gift_count)
            values (1, 0, true, 0, :maxResale, :maxFee, true, false, 0)
            on conflict (id) do nothing
            """, nativeQuery = true)
    void initialize(BigDecimal maxResale, BigDecimal maxFee);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from PlatformTransferPolicy p where p.id = 1")
    PlatformTransferPolicy lockCurrent();

    @Query(value = """
            select p.event_id from resale_policies p join events e on e.id = p.event_id
            where e.draft_deleted_at is null and p.enabled
                and (not :enabled or p.min_price_percent < :minResale
                    or p.max_price_percent > :maxResale or p.service_fee_percent > :maxFee)
            """, nativeQuery = true)
    Set<String> findAffectedResaleEvents(boolean enabled, BigDecimal minResale, BigDecimal maxResale, BigDecimal maxFee);

    @Query(value = """
            select p.event_id from gift_policies p join events e on e.id = p.event_id
            where e.draft_deleted_at is null and p.enabled
                and (not :enabled or (:requireEkyc and not p.require_ekyc)
                    or (:maxGiftCount > 0 and (p.max_gift_count = 0 or p.max_gift_count > :maxGiftCount)))
            """, nativeQuery = true)
    Set<String> findAffectedGiftEvents(boolean enabled, boolean requireEkyc, int maxGiftCount);
}
