package com.haloticket.event_service.blog.service;

/** Thông tin người gọi đã xác thực trong module Blog: mã user-service, cờ Admin nền tảng và điều kiện BTC. */
public record BlogActor(String userId, boolean platformAdmin, boolean eligibleOrganizer) {}
