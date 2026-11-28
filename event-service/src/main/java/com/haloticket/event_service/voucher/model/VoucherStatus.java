package com.haloticket.event_service.voucher.model;

/** Trạng thái voucher: nháp (chưa phát hành), đang dùng, đã tắt và đã hết hạn. */
public enum VoucherStatus {
    DRAFT, ACTIVE, INACTIVE, EXPIRED
}
