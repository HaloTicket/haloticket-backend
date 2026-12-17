package com.haloticket.event_service.event.repository;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.test.context.ContextConfiguration;
import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest(properties = {
    "spring.test.database.replace=none",
    "spring.datasource.url=jdbc:h2:mem:salereminders;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
    "spring.datasource.driver-class-name=org.h2.Driver",
    "spring.jpa.hibernate.ddl-auto=create-drop",
    "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect"
})
@ContextConfiguration(classes = EventSearchRepositoryTest.TestApp.class)
class SaleReminderRepositoryTest {
    @Autowired SaleReminderRepository repo;

    @Test void duplicatePutDoesNotResetTheWarningOrAffectOtherUsers() {
        var time = Instant.parse("2026-12-18T12:00:00Z");
        var opening = time.plusSeconds(900);
        repo.subscribe("e:u1", "e", "u1", opening, time);
        var first = repo.findOneById("e:u1").orElseThrow();
        first.setWarned(true);
        first.setCheckAt(opening);
        repo.flush();
        repo.subscribe("e:u1", "e", "u1", opening, time);
        repo.subscribe("e:u2", "e", "u2", opening, time);
        var due = repo.findTop200ByCheckAtLessThanEqualOrderByCheckAtAsc(time);
        assertEquals(1, due.size());
        assertEquals("u2", due.getFirst().getUserId());
        repo.deleteById("e:u2");
        assertEquals(1, repo.count());
        assertTrue(repo.findOneById("e:u1").orElseThrow().isWarned());
    }
}
