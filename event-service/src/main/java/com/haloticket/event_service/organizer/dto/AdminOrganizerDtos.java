package com.haloticket.event_service.organizer.dto;

import java.time.LocalDateTime;
import java.util.List;

public final class AdminOrganizerDtos {
    private AdminOrganizerDtos() {}

    public record Person(String name, String email) {}
    public record Row(String id, String name, String logoUrl, String email, Person owner, long memberCount,
                      long eventCount, String status, LocalDateTime createdAt) {}
    public record Impact(long members, long onSale, long ongoing, long pending) {}
    public record Member(String id, Person person, String role, LocalDateTime joinedAt, String status) {}
    public record EventItem(String id, String title, LocalDateTime startTime, LocalDateTime endTime,
                            String approvalStatus, String salesStatus) {}
    public record History(String id, String action, Person actor, LocalDateTime createdAt, String reason) {}
    public record Detail(Row organizer, String contactInformation, String description, EventItem firstApprovedEvent,
                         Impact impact, List<Member> members, List<EventItem> events, List<History> history) {}
    public record Decision(String reason, Boolean acknowledged) {}
}
