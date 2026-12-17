package com.haloticket.event_service.shared.config;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DatabaseSchemaInitializerTest {

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final DatabaseSchemaInitializer initializer = new DatabaseSchemaInitializer(jdbc);

    @Test
    void skipsAlterWhenColumnIsAlreadyText() {
        when(jdbc.queryForList(anyString(), eq(String.class), anyString(), anyString())).thenReturn(List.of("text"));

        initializer.run();

        verify(jdbc, never()).execute(anyString());
    }

    @Test
    void skipsAlterWhenColumnDoesNotExist() {
        when(jdbc.queryForList(anyString(), eq(String.class), anyString(), anyString())).thenReturn(List.of());

        initializer.run();

        verify(jdbc, never()).execute(anyString());
    }

    @Test
    void altersColumnsThatAreNotText() {
        when(jdbc.queryForList(anyString(), eq(String.class), anyString(), anyString()))
                .thenReturn(List.of("character varying"));

        initializer.run();

        verify(jdbc).execute("ALTER TABLE events ALTER COLUMN address TYPE TEXT;");
        verify(jdbc).execute("ALTER TABLE event_gallery ALTER COLUMN image_url TYPE TEXT;");
    }

    @Test
    void aFailingColumnDoesNotStopTheOthers() {
        when(jdbc.queryForList(anyString(), eq(String.class), anyString(), anyString()))
                .thenReturn(List.of("character varying"));
        org.mockito.Mockito.doThrow(new RuntimeException("boom"))
                .when(jdbc).execute("ALTER TABLE events ALTER COLUMN banner_url TYPE TEXT;");

        initializer.run();

        verify(jdbc).execute("ALTER TABLE event_gallery ALTER COLUMN image_url TYPE TEXT;");
    }
}
