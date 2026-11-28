package com.haloticket.event_service.event.model;

/** Kết quả lần đồng bộ vé gần nhất sang ticket-service: thành công ({@code SYNCED}) hoặc thất bại ({@code FAILED}). */
public enum TicketSyncStatus {
    SYNCED,
    FAILED
}
