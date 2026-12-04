# Nghiệm thu PLG Observability

Phạm vi kiểm thử là nhánh `feat/plg-observability` của backend và web trên Docker Desktop Linux. Stack kiểm thử dùng project, network, MongoDB, volume và SMTP riêng. Các service đang chạy của môi trường phát triển không bị thay thế. Kết quả gửi dưới đây đến SMTP kiểm thử, với người nhận dùng miền `test.invalid`.

## Từ hiện trạng đến cấu hình mới

- Trước triển khai, Compose observability chỉ có ba GUI quản trị. Spring Actuator có health và metrics trên cổng 9091, chưa có registry Prometheus. Web tạo lịch sử uptime từ snapshot và mô phỏng hành động gửi thử. Lỗi 503 của health tổng hợp Notification Service được tái hiện trong khi storage, readiness và liveness đều UP. Probe chính hiện đo storage, probe tổng hợp vẫn theo dõi riêng.
- Lượt chạy Docker đầu phát hiện biến môi trường histogram bind nhầm sang cấu hình percentiles của Spring Boot. JSON cấu hình hiện tại đã được xác minh bằng các container khởi động và xuất histogram. Loki mới dùng image không có `wget`, nên Compose và hướng dẫn operational thực hiện health/readiness theo cơ chế phù hợp với image đã pin.
- System Monitoring gọi Gateway và tái sử dụng Observability Service trong FastAPI. Grafana đánh giá và gửi webhook đến Notification Service. Không có service nghiệp vụ mới. Các lần chạy AI, RAG, SesiScan và usage chỉ bổ sung telemetry.
- Các file chính nằm ở `docker-observability.yml`, `.env.observability.example`, `observability/{prometheus,loki,grafana,alloy,blackbox,caddy}`, `ai-assistant-service/app/services/observability`, router `monitoring.py`, các lớp Java monitoring của Gateway và Notification Service, cùng các tab dưới `haloticket-web/src/features/admin/monitoring`. Web đã bỏ modal cảnh báo lưu localStorage và component biểu đồ uptime nội suy. CI mới kiểm định cấu hình PLG, còn CI backend nhận diện thay đổi để đồng bộ file.

## Hạ tầng và dữ liệu

| Thành phần | Image đã pin | Cổng nội bộ |
|---|---|---:|
| Prometheus | `prom/prometheus:v3.16.0` | 9090 |
| Loki | `grafana/loki:3.7.11` | 3100 |
| Grafana | `grafana/grafana:13.3.2` | 3000 |
| Alloy | `grafana/alloy:v1.22.0` | 12345 |
| Blackbox Exporter | `prom/blackbox-exporter:v0.29.1` | 9115 |
| Exporter tùy chọn | PostgreSQL 0.21.1, Redis 1.99.0, Kafka 1.11.0, MongoDB 0.55.0, Node 1.13.1 | 9187, 9121, 9308, 9216, 9100 |

Grafana mặc định bind `127.0.0.1:3001`. Prometheus, Loki, Alloy và exporter chỉ có cổng Docker. Caddy có mẫu cấu hình riêng. Stack dùng `haloticket-network`, mạng Grafana quản trị riêng và volume `haloticket-service-logs` chỉ đọc ở Alloy. Bốn volume dữ liệu giữ TSDB, log, Grafana và offset Alloy qua lần tạo lại container.

Prometheus scrape Spring, FastAPI, Keycloak, PLG, exporter và các job Blackbox HTTP, TCP, SSL. Keycloak dùng endpoint metrics hiện có. SSL/TLS cần đồng bộ danh sách đích của Blackbox và `ALERT_SSL_DOMAINS` khi thay miền. Log kiểm tra thực tế đến từ file Gateway và AI Assistant, với `service`, `environment`, `level`, `job` là nhãn. Correlation ID và request ID truy vấn trong nội dung thay vì nhãn lập chỉ mục. Audit tài khoản được đọc riêng qua User Service.

| Dữ liệu trên web | Nguồn |
|---|---|
| Service UP/DOWN, độ trễ probe và uptime theo thời gian | Blackbox. Eureka registration và trạng thái scrape là tín hiệu riêng |
| CPU, RAM, process uptime, JVM | Micrometer và Prometheus Python client |
| Lưu lượng, lỗi 5xx, P50/P95/P99, endpoint chậm | Histogram và counter của Spring, Gateway và FastAPI |
| Database, cache, Kafka | HikariCP và exporter khi có dữ liệu |
| Nhật ký, thống kê, truy vấn correlation ID và CSV | Loki và audit User Service |
| SSL/TLS | Blackbox, expiry thực và TLS handshake theo allowlist |
| Rule và trạng thái đánh giá | Grafana Alerting |
| Xác nhận, cấu hình kênh, lịch sử gửi | Notification Service và MongoDB |

Uptime tổng hợp đo các mẫu đồng thời có đủ probe thiết yếu. Tỷ lệ đo được, độ phủ và mẫu thiếu được giữ riêng. SLA 30 ngày còn trống khi chưa có đủ lịch sử.

Các dashboard được provision từ repo gồm System Overview, Microservices Health, HTTP Performance, JVM, Database & Cache, Kafka, AI Assistant, SSL, Application Logs và Observability Stack Health. Bộ rule mặc định gồm service down, PLG down, CPU, heap, 5xx, P95, SSL sắp hết hạn hoặc lỗi, HikariCP, Kafka lag và log ERROR tăng. Rule quản trị có thể cấu hình theo tín hiệu cố định, với interval do Grafana lưu. Webhook có bearer token nội bộ, dedup theo sự kiện và kênh, cooldown cho firing, hàng đợi lưu bền và lịch sử provider.

## Bằng chứng kiểm thử

| Kiểm tra | Kết quả |
|---|---|
| Docker Compose và validator Prometheus, Loki, Alloy, Blackbox | **PASS** |
| Khởi động năm container PLG trong project cách ly | **PASS** |
| 5/5 exporter trong profile tùy chọn và probe HTTP/TCP trong runtime xác minh hạ tầng | **PASS** |
| Scrape Gateway, Eureka, Notification và FastAPI | **PASS** |
| Xác nhận dữ liệu Blackbox cho hai đích SSL đã cấu hình | **PASS** |
| Grafana datasource health, tạo/chỉnh sửa/xóa rule thật, evaluation interval 30 giây | **PASS** |
| Grafana đánh giá rule thật, webhook có xác thực, SMTP thử nghiệm chấp nhận | **PASS** |
| Một lần gửi khi firing và một lần khi resolved dù gửi lại cùng sự kiện hai lần | **PASS** |
| Nút gửi thử qua API, hàng đợi và SMTP thử nghiệm | **PASS** |
| API admin qua Gateway, Customer/Organizer/Staff bị từ chối, đường dẫn quản trị nội bộ bị chặn | **PASS** |
| Correlation ID xuyên Gateway và FastAPI vào Loki, tìm kiếm và CSV sau khi tạo lại container | **PASS** |
| Grafana, metrics HTTP của Gateway và lịch sử uptime từ dữ liệu thu thập | **PASS** |
| Restart Eureka rồi kiểm tra AI tái đăng ký và API qua Gateway | **PASS** |
| Dừng rồi bật lại AI Assistant, PLG vẫn scrape, truy vấn log và gửi cảnh báo service DOWN | **PASS** |
| Dừng Loki hoặc Prometheus, dữ liệu còn khả dụng được giữ và UI có trạng thái nguồn phù hợp | **PASS** qua API của stack cách ly |
| Các bộ test Java ở mười module | **PASS** với 1.052 test được liệt kê, 47 test skip |
| Bộ test AI Assistant | **PASS** với 724 test qua, 52 skip vì điều kiện môi trường hoặc cấu hình test |
| Build web và kiểm thử web | **PASS** với 989 test qua khi giới hạn Vitest ở hai worker |
| Sáu tab trên Orca lấy dữ liệu từ Gateway của stack Docker cách ly | **PASS** qua cầu nối chỉ đọc cục bộ dùng tài khoản fixture. Kiểm tra bố cục sáng và tối |
| SMTP và Telegram production | **BLOCKED** vì chưa xác minh credential, người nhận và quyền gửi thật |
| Zalo | **NOT CONFIGURED**. Màn hình hiển thị trạng thái cấu hình, chưa có bằng chứng về OA/template/quyền gửi |
| SLA 30 ngày đầy đủ và tài nguyên trên VPS đích | **BLOCKED** cho đến khi thu đủ lịch sử và đo trên host triển khai |

Tại một mẫu Docker Desktop sau khởi động, Prometheus dùng khoảng 93 MiB, Loki 120 MiB, Alloy 126 MiB, Grafana 320 MiB, Blackbox 19 MiB. Mức CPU lần lượt khoảng 1,44%, 1,10%, 0,79%, 4,05%, 0,10%. Các volume mẫu dùng khoảng 3 MB cho Prometheus, 13 MB cho Loki, 396 MB cho Grafana và dưới 1 KB cho Alloy. Đây là số đo ngắn trên tập mục tiêu cách ly, dùng để đối chiếu khi đo lại với tải và retention thực.

Lượt Vitest mặc định có 12 lỗi trong các suite ngoài monitoring, gồm các test quá thời gian. Cùng năm suite đó qua 36/36 trên bản HEAD trước thay đổi khi giới hạn worker. Lượt chạy lại toàn bộ nhánh PLG có 989/989 test qua với `npm run test -- --maxWorkers=2 --testTimeout=12000`.

Node Exporter trên Docker Desktop đo VM Linux, không đại diện cho tài nguyên Windows host. Nguồn log đã xác minh là file trên volume dùng chung. Các tiến trình chỉ ghi vào stdout của runtime container cần cấu hình nguồn thu riêng nếu muốn đưa log đó vào Loki. Correlation được xác minh qua Gateway và FastAPI, chưa kiểm thử truyền ID qua toàn bộ consumer Kafka.

## Vận hành

Xem [runbook hạ tầng](../README.md) để tạo env, kiểm tra dung lượng, chạy đúng danh sách service với profile `plg`, mở Grafana qua Caddy, chuyển watchdog, dừng và rollback giữ volume. [Hướng dẫn VPS](../../DEPLOYMENT.md) ghi thứ tự backend, PLG và frontend, cũng như cấp quyền chi tiết qua Keycloak.

Các năng lực dùng lại cho tích hợp sau này gồm `services`, `observability`, `uptime`, `performance`, `slow_endpoints`, `search`, `statistics`, `Certificates.current`, `Certificates.check`, `Certificates.history`, `active_alerts`, `list_rules` và lịch sử cảnh báo qua Notification Service. Chúng dùng client được giới hạn concurrency, query template, trạng thái nguồn và timestamp. REST chịu trách nhiệm nhận dạng và phân quyền. Tích hợp MCP và AIOps chưa nằm trong release này.
