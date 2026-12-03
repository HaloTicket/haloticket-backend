package com.haloticket.event_service.event.dto;

/** Nhãn sự kiện và hồ sơ BTC liên kết để hiển thị yêu cầu chi trả. */
public record PayoutEventMetadata(String id, String title, String organizerUserId, String organizerName) {}
