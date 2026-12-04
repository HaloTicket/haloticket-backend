package com.haloticket.user_service.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@Slf4j
public class AdminSessionClients {
    private static final Pattern BROWSER = Pattern.compile("(?:EdgiOS|EdgA|Edg|OPR|OPiOS|Firefox|FxiOS|Chrome|CriOS|Version)/[0-9]+");
    private final JdbcTemplate jdbc;
    private volatile boolean schemaReady;

    public record Client(String device, String browser) {}
    public record SessionSnapshot(String id, String address, Instant startedAt, Instant lastAccess,
                                  List<String> applications, String device, String browser) {}

    private void ensureSchema() {
        if (schemaReady) return;
        synchronized (this) {
            if (schemaReady) return;
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS admin_session_clients (
                        user_subject varchar(255) NOT NULL,
                        session_id varchar(255) NOT NULL,
                        device varchar(64),
                        browser varchar(64),
                        observed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
                        started_at timestamptz,
                        last_access timestamptz,
                        masked_address varchar(64),
                        applications varchar(512),
                        PRIMARY KEY (user_subject, session_id)
                    )
                    """);
            jdbc.execute("ALTER TABLE admin_session_clients ADD COLUMN IF NOT EXISTS started_at timestamptz");
            jdbc.execute("ALTER TABLE admin_session_clients ADD COLUMN IF NOT EXISTS last_access timestamptz");
            jdbc.execute("ALTER TABLE admin_session_clients ADD COLUMN IF NOT EXISTS masked_address varchar(64)");
            jdbc.execute("ALTER TABLE admin_session_clients ADD COLUMN IF NOT EXISTS applications varchar(512)");
            schemaReady = true;
        }
    }

    public void observe(String subject, String session, String userAgent) {
        if (session == null || session.isBlank() || session.length() > 255) return;
        Client client = parse(userAgent);
        if (client == null) return;
        try {
            ensureSchema();
            int added = jdbc.update("""
                    insert into admin_session_clients (user_subject, session_id, device, browser)
                    values (?, ?, ?, ?) on conflict (user_subject, session_id) do update
                    set device = coalesce(admin_session_clients.device, excluded.device),
                        browser = coalesce(admin_session_clients.browser, excluded.browser)
                    where admin_session_clients.device is null or admin_session_clients.browser is null
                    """, subject, session, client.device(), client.browser());
            if (added > 0) jdbc.update("""
                    delete from admin_session_clients where user_subject = ?
                    and observed_at < current_timestamp - interval '30 days'
                    """, subject);
        } catch (DataAccessException ex) {
            log.warn("Could not record admin session client metadata for subject {}: {}", subject, ex.getMessage());
        }
    }

    public List<SessionSnapshot> endedSessions(String subject, List<KeycloakAuthPort.SessionDetails> active) {
        ensureSchema();
        var rows = active.stream().filter(session -> session.startedAt() != null).map(session -> {
            String applications = String.join(",", session.clients());
            return new Object[] { subject, session.id(), timestamp(session.startedAt()), timestamp(session.lastAccess()), session.address(),
                    applications.substring(0, Math.min(512, applications.length())) };
        }).toList();
        if (!rows.isEmpty()) jdbc.batchUpdate("""
                insert into admin_session_clients (user_subject, session_id, started_at, last_access, masked_address, applications)
                values (?, ?, ?, ?, ?, ?) on conflict (user_subject, session_id) do update
                set started_at = excluded.started_at, last_access = excluded.last_access,
                    masked_address = excluded.masked_address, applications = excluded.applications
                """, rows);
        Set<String> activeIds = active.stream().map(KeycloakAuthPort.SessionDetails::id).collect(java.util.stream.Collectors.toSet());
        return jdbc.query("""
                select session_id, masked_address, started_at, last_access, applications, device, browser
                from admin_session_clients where user_subject = ? and started_at is not null
                and observed_at >= current_timestamp - interval '30 days'
                order by last_access desc nulls last, started_at desc
                """, (rs, index) -> new SessionSnapshot(rs.getString("session_id"), rs.getString("masked_address"),
                rs.getTimestamp("started_at").toInstant(),
                rs.getTimestamp("last_access") == null ? null : rs.getTimestamp("last_access").toInstant(),
                rs.getString("applications") == null || rs.getString("applications").isBlank()
                        ? List.of() : List.of(rs.getString("applications").split(",")),
                rs.getString("device"), rs.getString("browser")), subject)
                .stream().filter(session -> !activeIds.contains(session.id())).limit(100).toList();
    }

    private static Timestamp timestamp(Instant time) { return time == null ? null : Timestamp.from(time); }

    public Map<String, Client> forSubject(String subject) {
        ensureSchema();
        return jdbc.query("""
                select session_id, device, browser from admin_session_clients where user_subject = ?
                and observed_at >= current_timestamp - interval '30 days'
                """, (ResultSet rows) -> {
            Map<String, Client> result = new HashMap<>();
            while (rows.next()) result.put(rows.getString("session_id"),
                    new Client(rows.getString("device"), rows.getString("browser")));
            return result;
        }, subject);
    }

    static Client parse(String userAgent) {
        if (userAgent == null || userAgent.length() > 1024 || !userAgent.startsWith("Mozilla/")) return null;
        String ua = userAgent.toLowerCase(Locale.ROOT);
        String device = null;
        if (ua.contains("iphone")) device = "iPhone";
        else if (ua.contains("ipad")) device = "iPad";
        else if (ua.contains("android")) device = "Android";
        else if (ua.contains("windows")) device = "Windows";
        else if (ua.contains("macintosh")) device = "macOS";
        else if (ua.contains("chrome os") || ua.contains("cros")) device = "ChromeOS";
        else if (ua.contains("linux")) device = "Linux";

        String browser = null;
        String marker = null;
        if (ua.contains("edg")) { browser = "Edge"; marker = "Edg"; }
        else if (ua.contains("opr/") || ua.contains("opios/")) { browser = "Opera"; marker = "OP"; }
        else if (ua.contains("firefox/") || ua.contains("fxios/")) { browser = "Firefox"; marker = "F"; }
        else if (ua.contains("chrome/") || ua.contains("crios/")) { browser = "Chrome"; marker = "C"; }
        else if (ua.contains("version/") && ua.contains("safari/")) { browser = "Safari"; marker = "Version"; }
        if (browser != null) {
            var versions = BROWSER.matcher(userAgent);
            while (versions.find()) {
                String value = versions.group();
                if (value.startsWith(marker)) {
                    browser += " " + value.substring(value.indexOf('/') + 1);
                    break;
                }
            }
        }
        return device == null && browser == null ? null : new Client(device, browser);
    }
}
