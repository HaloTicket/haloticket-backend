package com.haloticket.event_service.shared.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Đổi các cột văn bản dài (URL, mô tả, địa chỉ) sang kiểu {@code TEXT} khi khởi động.
 * Chỉ chạy {@code ALTER TABLE} khi cột chưa phải {@code text}: PostgreSQL từ chối cả lệnh đổi kiểu sang đúng kiểu
 * hiện tại nếu cột đang được view phụ thuộc (view phân tích của AI dùng {@code events.address},
 * {@code events.location_name}), và lỗi đó làm hỏng kết nối Hikari mỗi lần khởi động.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DatabaseSchemaInitializer implements CommandLineRunner {

    private static final String COLUMN_TYPE_SQL =
            "SELECT data_type FROM information_schema.columns "
                    + "WHERE table_schema = current_schema() AND table_name = ? AND column_name = ?";

    /** Cặp {tên bảng, tên cột} cần là TEXT. */
    private static final String[][] TEXT_COLUMNS = {
            {"events", "banner_url"},
            {"events", "thumbnail_url"},
            {"events", "description"},
            {"events", "confirmation_message"},
            {"events", "address"},
            {"events", "location_name"},
            {"event_organizers", "avatar_url"},
            {"event_organizers", "description"},
            {"event_organizers", "cover_image"},
            {"event_organizers", "contact_information"},
            {"event_gallery", "image_url"}
    };

    private final JdbcTemplate jdbcTemplate;

    /**
     * Với từng cột: bỏ qua nếu đã là TEXT hoặc không tồn tại, ngược lại đổi sang TEXT.
     * Câu lỗi chỉ được ghi cảnh báo, không chặn khởi động.
     * @param args tham số dòng lệnh, không dùng
     */
    @Override
    public void run(String... args) {
        log.info("Running database schema column type checks/updates for event_db...");
        for (String[] target : TEXT_COLUMNS) {
            String table = target[0];
            String column = target[1];
            try {
                List<String> types = jdbcTemplate.queryForList(COLUMN_TYPE_SQL, String.class, table, column);
                if (types.isEmpty()) {
                    log.debug("Skip {}.{}: column not found", table, column);
                    continue;
                }
                if ("text".equalsIgnoreCase(types.get(0))) {
                    log.debug("Skip {}.{}: already TEXT", table, column);
                    continue;
                }
                String query = "ALTER TABLE " + table + " ALTER COLUMN " + column + " TYPE TEXT;";
                jdbcTemplate.execute(query);
                log.info("Successfully executed: {}", query);
            } catch (Exception e) {
                log.warn("Schema update notice for {}.{}: {}", table, column, e.getMessage());
            }
        }
    }
}
