package com.haloticket.booking_service.dto.response;

import lombok.Data;
import java.time.LocalDateTime;
import java.util.List;

/** Dữ liệu sự kiện lấy từ event-service, chỉ gồm các trường booking-service cần. */
@Data
public class EventResponse {
    private boolean organizerSalesPaused;
    private String id;
    private String title;
    private String locationName;
    private String address;
    private LocalDateTime startTime;
    private List<EventShowtimeDto> showtimes;
    private LocalDateTime ticketSaleStartDate;
    private LocalDateTime ticketSaleEndDate;
    private List<SaleTier> tickets;
    private TicketsSync ticketsSync;
    public record TicketsSync(String status) {}
    public record SaleTier(String id, String showtimeId, LocalDateTime startSaleDate, LocalDateTime endSaleDate) {}
}
