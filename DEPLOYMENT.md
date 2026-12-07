# Low-Cost VPS Production Deployment Guide

This guide describes how to deploy the **HaloTicket** backend stack on affordable Cloud VPS providers (such as Hetzner, Contabo, DigitalOcean, or Linode) with 2GB–4GB of RAM.

---

## 1. System Requirements & Recommendations

| Parameter | Minimum (with Swap) | Recommended |
|---|---|---|
| **CPU** | 2 vCPU | 2–4 vCPU |
| **RAM** | 2 GB (+ 4GB Swap) | 4 GB (+ 2GB Swap) |
| **Disk** | 25 GB SSD/NVMe | 40 GB NVMe |
| **OS** | Ubuntu 22.04 / 24.04 LTS | Ubuntu 24.04 LTS |
| **Docker** | Docker Engine 24+ & Compose v2 | Docker Engine 26+ |

---

## 2. Server Provisioning & Swap Configuration

On servers with 2GB–4GB RAM, configuring a Swap file is essential to prevent Out-Of-Memory (OOM) kills during container startup.

```bash
# 1. Allocate 4GB swapfile
sudo fallocate -l 4G /swapfile
sudo chmod 600 /swapfile
sudo mkswap /swapfile
sudo swapon /swapfile

# 2. Persist swap across reboots
echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab

# 3. Optimize swappiness for microservices (favor RAM, swap on demand)
sudo sysctl vm.swappiness=15
echo 'vm.swappiness=15' | sudo tee -a /etc/sysctl.conf
```

---

## 3. Pre-Configured Docker Optimizations

The unified `docker-compose.yml` includes production-ready optimizations:

1. **JVM Memory Tuning**:
   - Microservices use `-XX:+UseSerialGC` instead of G1GC, saving ~40-50MB per JVM.
   - `-Xss256k` reduces per-thread stack size.
   - `JAVA_TOOL_OPTIONS` explicitly caps Heap (`-Xms64m -Xmx192m` or `-Xmx256m`) and Metaspace (`-XX:MaxMetaspaceSize=128m`).
2. **Container Limits**:
   - Total memory reservation across the 13 original containers is capped at **~3.55 GB**. `ai-assistant-service` adds its own cap (`AI_ASSISTANT_MEMORY_LIMIT`, default `384m`); check free RAM on the VPS before enabling it.
3. **Log Rotation**:
   - Every service is configured with `json-file` log driver capped at `3MB x 2 files` (max 78MB total disk).

---

## 4. Deployment Steps

### Step 1: Clone Repository & Setup Environment

```bash
git clone <repository_url> haloticket-backend
cd haloticket-backend

# Copy template and configure production secrets
cp .env.example .env
nano .env
```

Ensure you update:
- `POSTGRES_PASSWORD`: Strong random secret.
- `KEYCLOAK_ADMIN_PASSWORD`: Strong admin password.
- `JWT_SECRET`: Base64 256-bit key.
- `SMTP_USERNAME` and `SMTP_PASSWORD`: Production email provider (SendGrid, Mailgun, Amazon SES).
- `REDIS_PASSWORD`: used by Redis and, for rate limiting, by ai-assistant (Redis database 1).
- AI variables (see section 5 and `.env.example`): `GEMINI_API_KEY`, `GROQ_API_KEY`, `OPENAI_API_KEY`, `AI_DB_USER`/`AI_DB_PASSWORD`, `CHATBOT_EVENT_DATABASE_URL`, `CHATBOT_TICKET_DATABASE_URL`, `AI_OPS_DATABASE_URL`.

### Step 2: Launch Backend Stack

```bash
# Pull images and build custom microservice images
docker compose up -d --build

# Monitor health status of all 13 services
docker compose ps
```

### Step 3: Verify Status & Logs

```bash
# Check memory consumption per container:
docker stats --no-stream

# View logs for a specific service:
docker compose logs -f api-gateway
```

---

## 5. AI Assistant Service (ai-assistant-service, port 8089)

The service is image-only: there is **no bind mount** of the source code any more, so what runs is exactly the image CI built. Kafka is no longer used by it.

### Environment variables

| Variable | Purpose | Required |
|---|---|---|
| `POSTGRES_USER`, `POSTGRES_PASSWORD` | compose builds the shared-account URLs (`DATABASE_URL`, `EVENT_DB_URL`, `TICKET_DB_URL`, `BOOKING_DB_URL`) from them; the password must have no URL-special characters (`@ / : ? #`) | required |
| `REDIS_PASSWORD` | compose builds `REDIS_URL` (`redis://:<pw>@redis:6379/1`) for rate limits and the search cache | required |
| `GEMINI_API_KEY`, `GROQ_API_KEY`, `OPENAI_API_KEY` | model providers (Groq first, then OpenAI or Gemini; Gemini also for embeddings) | at least one |
| `KEYCLOAK_*`, `AI_DB_USER`, `AI_DB_PASSWORD` | token validation; read-only role `ai_readonly` for data analysis | as before |
| `CHATBOT_EVENT_DATABASE_URL`, `CHATBOT_TICKET_DATABASE_URL` | full URLs of role `ai_chatbot_ro` on event_db / ticket_db | required for the customer chatbot (else 503 `AI_DB_NOT_CONFIGURED`) |
| `AI_OPS_DATABASE_URL` | full URL of role `ai_writer` on ai_ops | optional (empty = metering off) |
| `AI_ADMIN_DATABASE_URL` | full URL of role `ai_admin_rw` on `ai_ops` (risk scores, decisions, pinned reports, dashboard summaries, analytics history and action receipts) | required for analytics history and pinned reports |
| `INTERNAL_API_BASE_URL` | gateway address ai-assistant uses to read events, users, reconciliation and resale with the admin's own token; default `http://api-gateway:8888` | optional |
| `RISK_*`, `ATTN_*`, `AI_RL_DASHBOARD_SUMMARY_PER_DAY`, `AI_MAX_TOKENS_DASHBOARD_SUMMARY` | risk level thresholds and "needs attention" thresholds; defaults in `docker-compose.yml` | optional |
| `AI_ASSISTANT_MEMORY_LIMIT` | container memory cap, default `384m` | optional |
| `AI_LLM_DEADLINE_SECONDS`, `AI_DAILY_CALL_BUDGET`, `AI_SEARCH_CACHE_SECONDS`, `AI_TRUSTED_PROXY_CIDRS`, `AI_RL_*`, `AI_MAX_TOKENS_*` | cost control and rate limits; defaults in `docker-compose.yml` and `.env.example` | optional |

### First deploy order

1. Apply the SQL scripts in order. Pass `-v ai_password='...'` where the script requires it.
   1. `haloticket-infrastructure/postgres/ai-ops/01-create-ai-ops-db.sql` on database `postgres`
   2. `.../ai-ops/02-ai-ops-schema.sql` on `ai_ops` (creates `ai_writer`)
   3. `.../ai-chatbot/01-ai-chatbot-ro-event-db.sql` on `event_db` (creates `ai_chatbot_ro`)
   4. `.../ai-chatbot/02-ai-chatbot-ro-ticket-db.sql` on `ticket_db` (same password as step 3)
   5. (admin intelligence, after step 2) `.../ai-admin/01-ai-admin-schema.sql` on `ai_ops`: `psql -U <owner> -d ai_ops -v ON_ERROR_STOP=1 -v ai_password='<new password>' -f 01-ai-admin-schema.sql` (creates the four tables and the role `ai_admin_rw`; the last SELECT in the file verifies the grants). Then set `AI_ADMIN_DATABASE_URL` in `.env`.
   6. `.../ai-admin/02-analytics-workspace.sql` on `ai_ops` as the database owner (adds analytics history, action receipts and pin metadata).
2. Set the environment variables in `.env` (the table above).
3. Deploy the backend (CI builds the image; see below), then deploy the web app.

### Updating ai-assistant

For an existing database with `01-ai-admin-schema.sql` applied, run `02-analytics-workspace.sql` before starting an image with the Admin Analytics workspace. Otherwise `GET /api/admin/analytics/queries` and `GET /api/admin/analytics/pins` return HTTP 503.

```bash
psql -U <owner> -d ai_ops -v ON_ERROR_STOP=1 -f haloticket-infrastructure/postgres/ai-admin/02-analytics-workspace.sql
```

The workspace's aggregate views for user signups, payment attempts and payout requests also require `.../ai-readonly/04-ai-admin-aggregates.sql`. Apply it as the PostgreSQL administrator after `01-ai-analytics-views.sql` and `02-ai-readonly-role.sql`, with a dedicated `stats_password` for the read-only statistics role.

For the booking and ticket views when those services use separate databases, apply `.../ai-readonly/05-ai-sales-views.sql` after `03-ai-organizer-scope.sql` and `04-ai-admin-aggregates.sql`. Pass the same `stats_password` to both scripts, including when rotating it. This gives the analytics service scoped access to sales aggregates and ticket inventory.

For local verification with the imported demo catalog, run `haloticket-infrastructure/postgres/dev/01-analytics-demo.sql` with `psql -v local_demo=true` on the developer cluster. It adds linked orders, payments and issued tickets for three existing demo events. Stable IDs let you rerun the seed without duplicating the records.

CI builds and pushes the image. On the VPS:

```bash
git pull origin develop
docker compose pull ai-assistant-service && docker compose up -d --no-deps ai-assistant-service
```

Environment variables and compose changes are only read when the container is recreated, so a change to `.env` needs the same `up -d --no-deps` command.

### Reverse proxy and client IP

The VPS uses Caddy v2: `reverse_proxy localhost:8888` with `header_up X-Forwarded-For {remote_host}`. ai-assistant takes the client IP from `X-Forwarded-For` (left-most value) only when the direct peer is inside `AI_TRUSTED_PROXY_CIDRS`; keep the gateway and ai-assistant ports bound to `127.0.0.1` so a client cannot reach them directly and forge the header.

### System monitoring data (CPU, memory, uptime, logs)

Spring services expose health, Micrometer metrics, and the Prometheus registry on the internal
Actuator port 9091. The gateway blocks Actuator paths on its public port. The PLG stack in
[`haloticket-infrastructure/docker-observability.yml`](haloticket-infrastructure/docker-observability.yml)
scrapes these services and FastAPI, reads the shared log volume, and runs independently of the AI Assistant process.
The HaloTicket Admin UI accesses the monitoring API through the gateway.

The [observability runbook](haloticket-infrastructure/README.md) covers configuration, resource checks,
backup, rollout, and rollback. The root Compose project starts the backend and monitoring together.

1. Review VPS headroom for PLG and any optional exporters you enable. Prepare the git-ignored configuration from
   `haloticket-infrastructure/.env.observability.example` and set `PLG_ENV_FILE=./haloticket-infrastructure/.env.observability`
   in the root `.env`. Keep the webhook secret in sync across both files. Retain the previous service tags and
   configuration before updating containers.
2. Make the instrumented backend images available through the existing backend deployment path. On the VPS,
   keep the default image pull policy and validate the combined project with `docker compose config --quiet`.
   Run `docker compose up -d` to start the combined project. Compose reuses the existing network and named volumes.
3. Connect Grafana to the dedicated Caddy site through its
   loopback port and require Grafana authentication. For remote UI access, set the server-side `GRAFANA_PUBLIC_URL`
   and the frontend's `VITE_GRAFANA_URL` to that authenticated site.
4. Validate an authorized monitoring request through the gateway, recent metrics and log ingestion, and Grafana
   datasource health. Deploy the web build after that check. Activate the authenticated notification webhook only
   when the receiver is ready, and coordinate the cutover from the existing watchdog.

The CI job for PLG validates configuration and runs component validators. Pulling shared changes to the VPS
does not start or recreate PLG containers. For a selective rollout or rollback under the combined project,
use the root Compose file with explicit service names. Keep the named volumes for metrics, logs, Grafana, and Alloy.
The standalone monitoring Compose file is still available for hosts that run PLG in a separate project.

Monitoring uses the current platform-admin access check. To apply narrower grants in Keycloak, enable
`MONITORING_SCOPED_ROLES_ENABLED` after assigning `MONITORING_READ` to the administrators who can see the page.
`MONITORING_LOG_READ`, `MONITORING_LOG_EXPORT`, `MONITORING_ALERT_ACK`, `MONITORING_RULE_WRITE`,
`MONITORING_CHANNEL_WRITE`, and `MONITORING_SEND_TEST` then control the matching API actions.

#### Cache Redis và điều khiển giám sát

- Monitoring API dùng Redis hiện có qua `REDIS_URL`. Đặt `MONITORING_CACHE_ENVIRONMENT` riêng theo môi trường.
  `MONITORING_CACHE_TTLS` nhận đối tượng JSON theo mẫu trong `.env.example`. Cấu hình
  `MONITORING_REDIS_CACHE_ENABLED=false` để bỏ qua cache tổng hợp. Chế độ Demo tiếp tục đọc SQLite riêng.
- Mỗi môi trường dùng tối đa 64 ô lưu kết quả đã nén, mỗi ô tối đa 32 KiB. Redis chỉ nhận thêm dữ liệu
  khi còn dư ít nhất `MONITORING_CACHE_REDIS_HEADROOM_MB` dưới ngưỡng `maxmemory`.
  Chính sách bộ nhớ của Redis và các key nghiệp vụ được giữ nguyên.
- Khi nguồn giám sát gặp lỗi, API có thể trả bản gần nhất và đánh dấu dữ liệu cũ. Tuổi dữ liệu lưu tạm
  sau TTL tối đa bằng giá trị nhỏ hơn giữa ba lần TTL của nhóm và `MONITORING_CACHE_STALE_SECONDS`.
  Nút **Kiểm tra ngay** làm mới cache theo giới hạn một lần mỗi 5 giây trên mỗi tiến trình API.
- Trạng thái bật/tắt và kết quả đã đọc được giữ trên volume của AI Assistant. Khi tắt, cả sáu tab vẫn xem được.
  Danh sách dịch vụ, chứng chỉ và cảnh báo dùng kết quả đã lưu từ lần cập nhật trước. Thao tác tắt không thu thập thêm.
  Biểu đồ và nhật ký chỉ đọc lịch sử đến mốc tắt, trong phạm vi dữ liệu còn lưu ở Prometheus và Loki.
  Đặt `MONITORING_ENABLED=true` để cho phép thay đổi từ Admin. Cấp thêm `MONITORING_OPERATE` khi bật
  phân quyền chi tiết. Công tắc này không thay đổi trạng thái container PLG.

Muốn dùng **Tắt dịch vụ** và **Khởi động lại**, đặt cùng một `MONITORING_RUNNER_TOKEN` ngẫu nhiên (43 đến 128 ký tự
URL-safe) trong cấu hình Compose và biến môi trường của tài khoản máy chủ chạy runner. Đặt
`AI_ASSISTANT_BIND_ADDRESS=127.0.0.1` cho cổng 8089. Từ thư mục `ai-assistant-service`, chạy runner với tên project đang chạy và danh sách
dịch vụ được phép, ví dụ:

```bash
python -m app.services.observability.restart_runner --project-name haloticket-backend --services event-service loki
```

Runner dùng Docker CLI trên máy chủ. Nút khả dụng khi runner đang kết nối và dịch vụ nằm trong danh sách
`--services`. Sau khi cập nhật backend, khởi động lại tiến trình runner để nó đăng ký khả năng bật/tắt.
Lệnh tắt giữ lại container và volume. Nút khởi động lại có thể bật lại container đã tắt trong project Compose.
API Gateway, AI Assistant và Discovery chỉ có lệnh khởi động lại để giữ đường điều khiển qua Admin.
Khi token để trống, Compose vẫn khởi động PLG bằng `docker compose up -d`.

### Post-deploy checks

```bash
# 1. the container runs from the image: no bind mount (expect empty output)
docker inspect haloticket-ai-assistant --format '{{range .Mounts}}{{.Type}} {{.Source}}{{"
"}}{{end}}'
# 2. healthy (process check only) and /health answers
docker compose ps ai-assistant-service
curl -s http://localhost:8089/health
# 3. rate limit: an empty body never reaches a model but still counts toward the limit
#    expect 422 six times, then 429
for i in 1 2 3 4 5 6 7; do curl -s -o /dev/null -w '%{http_code} ' -X POST http://localhost:8888/api/customer/smart-booking-chat -H 'Content-Type: application/json' -d '{}'; done
# 4. logs: no startup errors, a warning only if AI_OPS_DATABASE_URL is empty
docker compose logs --tail 50 ai-assistant-service
```

### Rollback

1. `git revert` the change on `develop` and push; CI rebuilds the previous code. Or redeploy a previous image tag: set `IMAGE_TAG=<previous sha>` and run `docker compose pull ai-assistant-service && docker compose up -d --no-deps ai-assistant-service`.
2. The new variables are harmless to the old image; the SQL roles and the `ai_ops` database can stay (each file has a commented ROLLBACK block).
3. If the chatbot is unavailable (503), the web app falls back to plain keyword search; no other service depends on ai-assistant.

---

## 6. Reverse Proxy (Caddy on the VPS; Nginx example)

The VPS runs Caddy v2 in front of the gateway:

```caddyfile
api.example.com {
    reverse_proxy localhost:8888 {
        header_up X-Forwarded-For {remote_host}
    }
}
```

Equivalent Nginx example:

To expose API Gateway (`8888`) and Keycloak (`9080`) securely over HTTPS on ports `80`/`443`:

```nginx
# Example Nginx configuration for API Gateway
server {
    listen 80;
    server_name api.haloticket.vn;
    return 301 https://$host$request_uri;
}

server {
    listen 443 ssl http2;
    server_name api.haloticket.vn;

    ssl_certificate /etc/letsencrypt/live/api.haloticket.vn/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/api.haloticket.vn/privkey.pem;

    client_max_body_size 20M;

    location / {
        proxy_pass http://127.0.0.1:8888;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
    }
}
```

---

## 7. Maintenance Commands

```bash
# Restart the stack:
docker compose restart

# Stop all containers (data is preserved in Docker volumes):
docker compose down

# Clean unused build cache to reclaim disk space:
docker system prune -f
```
