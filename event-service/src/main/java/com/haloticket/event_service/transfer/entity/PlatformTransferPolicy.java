package com.haloticket.event_service.transfer.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.Instant;

@Entity
@Table(name = "platform_transfer_policy")
@Getter
@Setter
public class PlatformTransferPolicy {
    public static final int SINGLETON_ID = 1;
    public static final BigDecimal MAX_RES  = new BigDecimal("9999.999");
    public static final BigDecimal MAX_FEE = new BigDecimal("100");

    @Id
    private Integer id = SINGLETON_ID;
    @Version
    private Long version;
    @Column(nullable = false)
    private boolean resaleEnabled = true;
    @Column(nullable = false, precision = 7, scale = 3)
    private BigDecimal minResalePercent = BigDecimal.ZERO;
    @Column(nullable = false, precision = 7, scale = 3)
    private BigDecimal maxResalePercent = MAX_RES;
    @Column(nullable = false, precision = 7, scale = 3)
    private BigDecimal maxServiceFeePercent = MAX_FEE;
    @Column(nullable = false)
    private boolean giftEnabled = true;
    @Column(nullable = false)
    private boolean requireGiftEkyc;
    @Column(nullable = false)
    private int maxGiftCount;
    private Instant updatedAt;
    private String updatedBy;
}
