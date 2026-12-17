package com.haloticket.ticket_service.dto.response;

import com.haloticket.ticket_service.enums.TicketTypeStatus;

import lombok.Builder;
import lombok.Data;

/** Thông tin một loại vé trả về cho client: giá, các số lượng (tổng, còn lại, đang giữ, đã bán) và giới hạn mua mỗi đơn. */
@Data
@Builder
public class TicketTypeResponse {
    private String id;
    private String eventId;
    private String showtimeId;
    private java.time.LocalDateTime startSaleDate;
    private java.time.LocalDateTime endSaleDate;
    private String name;
    private Double price;
    private Boolean isFree;
    private Integer totalQuantity;
    private Integer initialQuantity;
    private Integer availableQuantity;
    private Integer remainingQuantity;
    private Integer heldQuantity;
    private Integer soldQuantity;
    private Integer minPerOrder;
    private Integer maxPerOrder;
    private String description;
    private TicketTypeStatus status;
}
