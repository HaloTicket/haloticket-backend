# HaloTicket Infrastructure & Observability Stack

This directory contains the complete **Docker-based infrastructure, Identity and Access Management (Keycloak IAM), and Observability tooling** for the **HaloTicket Microservices Platform**.

---

## Table of Contents
- [1. Overview](#1-overview)
- [2. Architecture & Service Breakdown](#2-architecture--service-breakdown)
- [3. Directory Structure](#3-directory-structure)
- [4. Getting Started](#4-getting-started)
- [5. Keycloak IAM Auto-Configuration](#5-keycloak-iam-auto-configuration)
- [6. Observability & Monitoring Tools](#6-observability--monitoring-tools)
- [7. API Testing with Postman](#7-api-testing-with-postman)
- [8. Useful Commands & Troubleshooting](#8-useful-commands--troubleshooting)
- [9. Production Deployment Guide](#9-production-deployment-guide)
- [10. PLG Observability Stack (Prometheus, Loki, Grafana, Alloy, Blackbox)](#10-plg-observability-stack-prometheus-loki-grafana-alloy-blackbox)

---

## 1. Overview

To optimize developer machine resources (RAM/CPU) and follow microservices operational best practices, the infrastructure is split into **two independent Docker Compose configurations**:

1. **Core Infrastructure (`docker-compose.yml`)**: Contains mission-critical datastores and identity broker required to run and develop backend microservices (*PostgreSQL, Redis, Apache Kafka, Keycloak*).
2. **Observability Stack (`docker-observability.yml`)**: Contains both the on-demand web-based management GUIs (*pgAdmin 4, Kafka-UI, RedisInsight*, default profile) and the independent **PLG Observability Stack** (*Prometheus, Loki, Grafana, Grafana Alloy, Blackbox Exporter* under `--profile plg`, plus optional `--profile plg-exporters` and `--profile plg-host`).

---

## 2. Architecture & Service Breakdown

### Core Services (`docker-compose.yml`)

| Service | Container Name | Image | Host Port | Internal Port | Purpose |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **PostgreSQL** | `haloticket-postgres` | `postgres:16-alpine` | `5433` | `5432` | Relational database (initializes 8 microservice DBs) |
| **Redis** | `haloticket-redis` | `redis:7-alpine` | `6379` | `6379` | High-performance cache & distributed locking (AOF enabled) |
| **Apache Kafka** | `haloticket-kafka` | `apache/kafka:3.7.0` | `9092` | `9092` / `29092` | Event streaming broker (KRaft mode, ZooKeeper-less) |
| **Keycloak IAM** | `haloticket-keycloak` | `quay.io/keycloak/keycloak:24.0.4` | `9080` | `8080` | OpenID Connect / OAuth2 Identity Provider (Quarkus engine) |

### Observability Tools (`docker-observability.yml`)

| Tool | Container Name | Image | Host Port | Purpose | Pre-configured Credentials / Details |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **pgAdmin 4** | `haloticket-pgadmin` | `dpage/pgadmin4:latest` | `5050` | Web GUI for PostgreSQL | `admin@haloticket.com` / `admin`<br>*(Auto-loaded server: `HaloTicket Postgres`)* |
| **Kafka-UI** | `haloticket-kafka-ui` | `provectuslabs/kafka-ui:latest` | `9090` | Kafka Topic & Consumer Monitor | Cluster: `haloticket` via `kafka:29092` |
| **RedisInsight** | `haloticket-redis-insight` | `redis/redisinsight:latest` | `5540` | Redis Key, Memory & Pub/Sub GUI | Connect to host `redis`, port `6379` |

---

## 3. Directory Structure

```bash
haloticket-infrastructure/
├── docker-compose.yml            # Core services definition (Postgres, Redis, Kafka, Keycloak)
├── docker-observability.yml      # Observability tooling definition (pgAdmin, Kafka-UI, RedisInsight)
├── .env.example                  # Environment variables template with placeholder guidance
├── .env                          # Local environment variables (git-ignored)
├── postgres/
│   └── init/
│       └── 01-create-databases.sql # SQL script creating all 8 microservice databases
├── keycloak/
│   └── realm-export.json         # Complete Keycloak realm configuration for auto-import
├── pgadmin/
│   └── servers.json              # Pre-configured PostgreSQL connection for pgAdmin
├── postman/
│   └── HaloTicket-Keycloak.postman_collection.json # Ready-to-use API testing collection
└── README.md
```

---

## 4. Getting Started

### Prerequisites
- **Docker Desktop** (or Docker Engine 24+ & Docker Compose v2)
- **Git**

---

### Step 1: Prepare Environment Variables
Create your local `.env` configuration file by copying `.env.example`:

```bash
# On Windows (PowerShell)
copy .env.example .env

# On Linux / macOS
cp .env.example .env
```

Adjust the values in `.env` if you need custom passwords or custom host ports.

---

### Step 2: Start Core Infrastructure
From the `haloticket-infrastructure` folder (or backend root), run:

```bash
docker compose up -d
```

> **Note:** On the first startup, PostgreSQL will automatically execute `01-create-databases.sql` to initialize all databases. Keycloak will then wait for PostgreSQL to become healthy and automatically import the `haloticket-realm` configuration from `keycloak/realm-export.json`.

Verify that all containers are healthy:
```bash
docker ps
```

---

### Step 3: (Optional) Launch Observability Stack
When you need to inspect database tables, browse Kafka messages, or inspect Redis cache keys:

```bash
docker compose -f docker-observability.yml up -d
```

#### Accessing Observability Dashboards:
- **pgAdmin 4:** [http://localhost:5050](http://localhost:5050)
  - Login: `admin@haloticket.com` / `admin`
  - In the left sidebar, expand **Servers** -> **HaloTicket Postgres (Local)** to view all databases.
- **Kafka-UI:** [http://localhost:9090](http://localhost:9090)
  - View Kafka topics, consumer lag, and produce/consume test messages.
- **RedisInsight:** [http://localhost:5540](http://localhost:5540)
  - Connect to host: `redis`, port: `6379`, password: `secretpassword`.

To stop the observability tools and free up RAM:
```bash
docker compose -f docker-observability.yml down
```

---

## 5. Keycloak IAM Auto-Configuration

The Keycloak server automatically initializes with the **`haloticket-realm`** Realm. Zero manual clicks in the web console are required.

- **Admin Web Console:** [http://localhost:9080](http://localhost:9080) *(Username: `admin` / Password: `admin`)*
- **OIDC Discovery URL:** `http://localhost:9080/realms/haloticket-realm/.well-known/openid-configuration`
- **Token Endpoint:** `http://localhost:9080/realms/haloticket-realm/protocol/openid-connect/token`

### Pre-configured Clients

1. **`user-service`** *(Confidential Client)*:
   - Secret: `user-service-secret`
   - Service Accounts Enabled: `true` (equipped with `realm-management:manage-users` to manage users programmatically).
   - Direct Access Grants (Password grant): `true`.
2. **`haloticket-web`** *(Public Client)*:
   - Built for Next.js / React Web Frontend.
   - PKCE Challenge Method: `S256`.
   - Allowed Redirect URIs: `http://localhost:3000/*`, `http://localhost:5173/*`.
3. **`haloticket-mobile`** *(Public Client)*:
   - Built for Flutter / React Native mobile applications with PKCE `S256`.
   - Allowed Redirect URI: `haloticket://oauth/callback`.
4. **`api-gateway`** *(Resource Server Client)*:
   - Bearer-only token validation and claim forwarding.

### Pre-configured Realm Roles
- `ROLE_ADMIN`: Platform Administrator.
- `ROLE_ORGANIZER`: Event Organizer (create events, publish ticket categories).
- `ROLE_STAFF`: Event Staff / Ticket Inspector.
- `ROLE_USER`: Standard Customer (Default role assigned upon registration).

### Seeded Test Accounts
| Username | Email | Password | Assigned Roles | Description |
| :--- | :--- | :--- | :--- | :--- |
| `admin` | `admin@haloticket.vn` | `HaloAdmin@2026` | `ROLE_ADMIN`, `ROLE_USER` | Platform Administrator |
| `organizer` | `organizer@haloticket.vn` | `HaloOrganizer@2026` | `ROLE_ORGANIZER`, `ROLE_USER` | IDECAF Organizer |
| `hoangdung` | `hoangdung@haloticket.vn` | `HaloOrganizer@2026` | `ROLE_ORGANIZER`, `ROLE_USER` | Hoang Dung Organizer |
| `customer` | `customer@haloticket.vn` | `HaloCustomer@2026` | `ROLE_USER` | Standard Ticket Buyer |
| `staff` | `staff@haloticket.vn` | `HaloStaff@2026` | `ROLE_STAFF`, `ROLE_USER` | Ticket Inspector |
| `seller1` | `seller1@haloticket.vn` | `HaloSeller@2026` | `ROLE_USER` | Resale Seller |
| `user` | `user@haloticket.com` | `HaloUser@2026` | `ROLE_USER` | Fallback Test User |

---

## 6. PostgreSQL Multi-Database Initialization

The initialization script [postgres/init/01-create-databases.sql](file:///d:/HaloTicket/HaloTicket_Repo/haloticket-backend/haloticket-infrastructure/postgres/init/01-create-databases.sql) automatically provisions individual isolated databases for each microservice:

1. `user_db`: User service, identity profile, and eKYC data.
2. `event_db`: Event catalogue, venue configurations, and schedules.
3. `ticket_db`: Ticket definitions, QR codes, and seat inventory.
4. `booking_db`: Order bookings, reservations, and hold locks.
5. `payment_db`: Payment transactions, ledger, and gateway logs.
6. `marketplace_db`: Secondary ticket resale marketplace.
7. `keycloak_db`: Keycloak IAM internal system data.

The notification service uses the MongoDB database `haloticket_notifications` for its inbox, templates, delivery history and announcement batches. Existing PostgreSQL environments retain the legacy `notification_db` for migration.

---

## 7. API Testing with Postman

A comprehensive Postman Collection is provided in:
[postman/HaloTicket-Keycloak.postman_collection.json](file:///d:/HaloTicket/HaloTicket_Repo/haloticket-backend/haloticket-infrastructure/postman/HaloTicket-Keycloak.postman_collection.json)

### Included Requests:
1. **0. OpenID Configuration (Discovery):** Fetch OIDC endpoints and public keys.
2. **1. Get Admin Access Token:** Authenticate master admin to call Keycloak Admin REST APIs (`admin` / `admin`).
3. **2. Customer Login (Direct Grant):** Authenticate `customer@haloticket.vn` / `HaloCustomer@2026` and retrieve JWT Bearer token.
4. **3. Organizer Login (Direct Grant):** Authenticate `organizer@haloticket.vn` / `HaloOrganizer@2026`.
5. **4. Refresh Access Token:** Exchange `refresh_token` for a renewed `access_token`.
6. **5. Get User Info:** Call `/protocol/openid-connect/userinfo` with access token.
7. **6. Admin - Create User:** Call Keycloak Admin REST API to provision a new user programmatically.

---

## 8. Useful Commands & Troubleshooting

### Stopping Services
```bash
# Stop core infrastructure
docker compose down

# Stop observability stack
docker compose -f docker-observability.yml down
```

### Complete Reset (Wipe All Databases & Start Fresh)
```bash
docker compose down -v
docker compose up -d
```

### Viewing Logs
```bash
# Tail Keycloak logs
docker logs -f haloticket-keycloak

# Tail PostgreSQL logs
docker logs -f haloticket-postgres

# Tail Kafka logs
docker logs -f haloticket-kafka
```

### Testing Token via CLI (PowerShell / CMD / Bash)

**Universal Single-Line Command (Works in PowerShell, CMD, Git Bash, macOS, Linux):**
```bash
curl.exe -X POST http://localhost:9080/realms/haloticket-realm/protocol/openid-connect/token -d "grant_type=password" -d "client_id=user-service" -d "client_secret=user-service-secret" -d "username=admin@haloticket.vn" -d "password=HaloAdmin@2026"
```

**PowerShell Native Script:**
```powershell
$body = @{
    grant_type = 'password'
    client_id = 'user-service'
    client_secret = 'user-service-secret'
    username = 'admin@haloticket.vn'
    password = 'HaloAdmin@2026'
}
Invoke-RestMethod -Uri "http://localhost:9080/realms/haloticket-realm/protocol/openid-connect/token" -Method POST -Body $body
```


---

## 9. Production Deployment Guide

When deploying to a remote Linux VPS (Ubuntu/Debian) or cloud infrastructure behind a reverse proxy (e.g., Nginx, Traefik, Caddy, Cloudflare, AWS ALB):

### 1. Configure `.env` for Production
```env
# Production PostgreSQL credentials
POSTGRES_USER=haloticket_prod
POSTGRES_PASSWORD=SuperStrongGeneratedPassword_123!
POSTGRES_PORT=5432

# Production Redis credentials
REDIS_PASSWORD=AnotherStrongPassword_456!
REDIS_PORT=6379

# Production Kafka broker IP / Domain
KAFKA_HOST=kafka.haloticket.com
KAFKA_PORT=9092

# Keycloak Production Domain & Strict SSL
KEYCLOAK_HOSTNAME=auth.haloticket.com
KEYCLOAK_HOSTNAME_STRICT=true
KC_PROXY_HEADERS=xforwarded
KEYCLOAK_ADMIN_PASSWORD=KeycloakSuperAdminPass_789!
```

### 2. Nginx Reverse Proxy Snippet (SSL Termination)
```nginx
server {
    listen 443 ssl http2;
    server_name auth.haloticket.com;

    ssl_certificate /etc/letsencrypt/live/auth.haloticket.com/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/auth.haloticket.com/privkey.pem;

    location / {
        proxy_pass http://127.0.0.1:9080;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto https;
        proxy_set_header X-Forwarded-Port 443;
    }
}
```

### 3. Persistent Backups
- **PostgreSQL backup:**
  ```bash
  docker exec -t haloticket-postgres pg_dumpall -U haloticket > backup_$(date +%Y%m%d).sql
  ```
- **PostgreSQL restore:**
  ```bash
  cat backup_20260828.sql | docker exec -i haloticket-postgres psql -U haloticket
  ```

---

## 10. PLG Observability Stack (Prometheus, Loki, Grafana, Alloy, Blackbox)

### 10.1. Architecture & Independence

Từ thư mục gốc backend, `docker compose up -d` chạy backend cùng Prometheus, Loki, Grafana,
Alloy và Blackbox Exporter. Chuẩn bị `.env.observability` và đặt
`PLG_ENV_FILE=./haloticket-infrastructure/.env.observability` trong `.env` ở thư mục gốc.

- Profile `plg-exporters` bổ sung chỉ số PostgreSQL, Redis, Kafka và MongoDB.
- Profile `plg-tools` mở pgAdmin, Kafka UI và RedisInsight khi chạy bằng Compose gốc.
- Profile `plg-host` bật Node Exporter trên VPS Linux.

Các lệnh dùng `-f haloticket-infrastructure/docker-observability.yml` bên dưới dành cho cách chạy PLG
theo project riêng. Nếu đã khởi động bằng Compose gốc, hãy dùng Compose gốc để kiểm tra, dừng hoặc
rollback từng dịch vụ. Hai cách dùng cùng tên container và volume nên chỉ chạy một cách trên mỗi máy.

- **Independent Infrastructure Layer**: Prometheus, Loki, Grafana, Grafana Alloy, Blackbox Exporter, and optional exporters run inside `haloticket-infrastructure/docker-observability.yml` using the existing `haloticket-network` bridge network and a read-only mount of `haloticket-service-logs` (`/logs:ro`).
- **No Docker Socket**: Alloy tails the shared `/logs/*.log` volume directly rather than mounting `/var/run/docker.sock`. Per-container CPU/RAM/network metrics are intentionally omitted from PLG infrastructure when Docker socket access is disallowed (cAdvisor is not included); process CPU/RAM/JVM metrics come from each service's `/actuator/prometheus` or `/metrics` endpoint, and Linux host metrics come from `--profile plg-host` (`node-exporter`).
- **AI & Gateway Independence**: PLG does not register in Eureka, does not route internal scrapes through `api-gateway`, and has zero dependency on `ai-assistant-service`, LLMs, MCP, or AIOps. Even if `ai-assistant-service` stops, Prometheus continues scraping, Alloy continues shipping logs to Loki, and Grafana Alerting continues evaluating rules and dispatching webhooks to `notification-service`.
- **Network Separation**: Internal scrapes and log pushes traverse `haloticket-network` without publishing host ports for Prometheus (`9090`), Loki (`3100`), Alloy (`12345`), Blackbox (`9115`), or exporters. Only Grafana (`3000` -> `127.0.0.1:3001` by default) is published on loopback and attached to both `haloticket-network` and the separate `observability-admin` bridge network.

### 10.2. Directory Structure (`haloticket-infrastructure/observability/`)
```text
haloticket-infrastructure/
├── .env.observability.example
├── docker-observability.yml
└── observability/
    ├── alloy/
    │   └── config.alloy
    ├── blackbox/
    │   └── blackbox.yml
    ├── caddy/
    │   └── Caddyfile.grafana.example
    ├── grafana/
    │   ├── dashboards/                  # 10 provisioned JSON dashboards
    │   └── provisioning/
    │       ├── alerting/                # Baseline rules + conditional webhook policy
    │       ├── dashboards/
    │       └── datasources/             # Stable UIDs: prometheus, loki
    ├── loki/
    │   └── loki-config.yml
    └── prometheus/
        ├── prometheus.yml
        ├── rules/
        │   └── recording-rules.yml
        └── targets/
            └── ssl-domains.yml          # Server-controlled SSL allowlist
```

### 10.3. Services, Pinned Versions, Ports & Profiles

| Profile | Service | Pinned Image | Internal Port | Host Port | Persistent Volume |
|---|---|---|---|---|---|
| *(default)* | `pgadmin` | `dpage/pgadmin4:latest` | `80` | `127.0.0.1:5050` | `haloticket-pgadmin-data` |
| *(default)* | `kafka-ui` | `provectuslabs/kafka-ui:latest` | `8080` | `127.0.0.1:9090` | — |
| *(default)* | `redis-insight` | `redis/redisinsight:latest` | `5540` | `127.0.0.1:5540` | `haloticket-redis-insight-data` |
| `plg` | `prometheus` | `prom/prometheus:v3.16.0` | `9090` | *(none)* | `haloticket-prometheus-data` |
| `plg` | `loki` | `grafana/loki:3.7.11` | `3100` / `9096` | *(none)* | `haloticket-loki-data` |
| `plg` | `alloy` | `grafana/alloy:v1.22.0` | `12345` | *(none)* | `haloticket-alloy-data` (offsets) |
| `plg` | `blackbox-exporter` | `prom/blackbox-exporter:v0.29.1` | `9115` | *(none)* | — |
| `plg` | `grafana` | `grafana/grafana:13.3.2` | `3000` | `127.0.0.1:3001` | `haloticket-grafana-data` |
| `plg-exporters` | `postgres-exporter` | `prometheuscommunity/postgres-exporter:v0.21.1` | `9187` | *(none)* | — |
| `plg-exporters` | `redis-exporter` | `oliver006/redis_exporter:v1.99.0-alpine` | `9121` | *(none)* | — |
| `plg-exporters` | `kafka-exporter` | `danielqsj/kafka-exporter:v1.11.0` | `9308` | *(none)* | — |
| `plg-exporters` | `mongodb-exporter` | `percona/mongodb_exporter:0.55.0` | `9216` | *(none)* | — |
| `plg-host` | `node-exporter` | `prom/node-exporter:v1.13.1` | `9100` | *(none)* | — |

> **Why Grafana defaults to port `3001` & loopback binds:** `kafka-ui` already uses host port `9090` and frontend dev uses `3000`/`5173`. Publishing Grafana exclusively on `127.0.0.1:3001` avoids all host port conflicts. The three legacy GUI tools (`pgadmin`, `kafka-ui`, `redis-insight`) now also bind to `127.0.0.1` by default (backwards-compatible for local `http://localhost:5050|9090|5540`, with opt-in `PGADMIN_BIND_ADDRESS` / `KAFKA_UI_BIND_ADDRESS` / `REDIS_INSIGHT_BIND_ADDRESS` overrides). Because `grafana/loki:3.7.11` and `percona/mongodb_exporter:0.55.0` are distroless images without an in-container shell/`wget`, Loki uses `condition: service_started` in `depends_on` and its real readiness (`http://loki:3100/ready`) is monitored externally by `blackbox-http`, `haloticket-observability`, and `docker exec haloticket-prometheus wget -qO- http://loki:3100/ready` (while `mongodb-exporter` is monitored via `up{job="haloticket-infra-exporters",service="mongodb"}`).

### 10.4. Environment Variables & Fail-Closed Guards
1. Copy the template (never commit `.env.observability`):
   ```bash
   cp haloticket-infrastructure/.env.observability.example haloticket-infrastructure/.env.observability
   ```
2. Set a strong `GRAFANA_ADMIN_PASSWORD` (the Grafana container fails closed and exits non-zero if `GRAFANA_ADMIN_PASSWORD` is empty or left at `change-me-strong-grafana-password`).
3. **Conditional Alert Webhook**: `NOTIFICATION_MONITORING_WEBHOOK_URL` defaults to `http://notification-service:8086/api/internal/monitoring/grafana`. Grafana provisions the active webhook contact point (`ht-contact-notification-webhook` with `Authorization: Bearer ${MONITORING_WEBHOOK_TOKEN}`) and default notification policy **only** when `MONITORING_WEBHOOK_TOKEN` is set to a non-placeholder secret; otherwise it deletes/resets the webhook contact point (`contact-points-inactive.yml`) so alert rules evaluate without attempting unauthenticated deliveries.
4. **Backend Monitoring Base URL**: Backend (`ai-assistant-service`) sets `NOTIFICATION_MONITORING_URL=http://notification-service:8086` (base URL only, distinct from the full Grafana webhook endpoint above).
5. **Grafana Service Account for Python Rule CRUD**: Create a dedicated Grafana Service Account (`haloticket-monitoring-api`) with Admin (or Alerting Editor + Folder Editor on `haloticket-monitoring`) role and pass its generated token to `GRAFANA_SERVICE_ACCOUNT_TOKEN` in root `.env`:
   - **UI**: Grafana -> **Administration -> Users and access -> Service accounts -> Add service account** -> **Add service account token**.
   - **HTTP API** (example against loopback `127.0.0.1:3001`):
     ```bash
     curl -s -X POST -u "${GRAFANA_ADMIN_USER}:${GRAFANA_ADMIN_PASSWORD}" \
       -H "Content-Type: application/json" \
       -d '{"name":"haloticket-monitoring-api","role":"Admin"}' \
       http://127.0.0.1:3001/api/serviceaccounts
     # Tạo token cho tài khoản dịch vụ theo ID vừa nhận (ví dụ id=2).
     curl -s -X POST -u "${GRAFANA_ADMIN_USER}:${GRAFANA_ADMIN_PASSWORD}" \
       -H "Content-Type: application/json" \
       -d '{"name":"backend-rule-crud"}' \
       http://127.0.0.1:3001/api/serviceaccounts/2/tokens
     ```
   Python rule CRUD uses Grafana `rules.alerting.grafana.app/v1beta1` API, folder UID `haloticket-monitoring`, and datasource UIDs `prometheus` / `loki`. Provisioned baseline rules carry `managed_by=provisioning` so admin-created API rules remain separate.

### 10.5. Operational Commands (Run from `haloticket-backend/`)

> **Important:** `pgadmin`, `kafka-ui`, and `redis-insight` remain in the default profile for backwards compatibility, so always pass explicit PLG service names to `pull`, `up`, `ps`, `logs`, `stop`, and `rm` when operating PLG. Never run `docker compose ... --profile plg up -d` without service names (that would also start the legacy GUI tools), and never use `down` as a project-wide rollback.

```bash
# 1. Kiểm tra cấu hình của ba công cụ quản trị hiện có bằng môi trường mặc định.
docker compose -f haloticket-infrastructure/docker-observability.yml config --quiet

# 2. Kiểm tra toàn bộ cấu hình PLG.
docker compose --env-file haloticket-infrastructure/.env.observability -f haloticket-infrastructure/docker-observability.yml --profile plg --profile plg-exporters --profile plg-host config --quiet

# 3. Chỉ khởi động hoặc dừng pgAdmin, Kafka UI và RedisInsight.
docker compose -f haloticket-infrastructure/docker-observability.yml up -d pgadmin kafka-ui redis-insight
docker compose -f haloticket-infrastructure/docker-observability.yml stop pgadmin kafka-ui redis-insight

# 4. Tải image và khởi động đúng các dịch vụ PLG có trong danh sách.
docker compose --env-file haloticket-infrastructure/.env.observability -f haloticket-infrastructure/docker-observability.yml --profile plg pull prometheus loki grafana alloy blackbox-exporter
docker compose --env-file haloticket-infrastructure/.env.observability -f haloticket-infrastructure/docker-observability.yml --profile plg up -d prometheus loki grafana alloy blackbox-exporter

# 5. Chạy PLG và exporter hạ tầng. Thêm tệp .env ở thư mục gốc nếu mật khẩu DB hoặc Redis nằm trong đó.
docker compose --env-file .env --env-file haloticket-infrastructure/.env.observability -f haloticket-infrastructure/docker-observability.yml --profile plg --profile plg-exporters up -d prometheus loki grafana alloy blackbox-exporter postgres-exporter redis-exporter kafka-exporter mongodb-exporter

# 6. Bật thu thập chỉ số máy chủ Linux trên VPS.
docker compose --env-file .env --env-file haloticket-infrastructure/.env.observability -f haloticket-infrastructure/docker-observability.yml --profile plg --profile plg-exporters --profile plg-host up -d prometheus loki grafana alloy blackbox-exporter postgres-exporter redis-exporter kafka-exporter mongodb-exporter node-exporter

# 7. Kiểm tra sức khỏe container và nhật ký của các dịch vụ PLG.
docker compose --env-file haloticket-infrastructure/.env.observability -f haloticket-infrastructure/docker-observability.yml --profile plg ps prometheus loki grafana alloy blackbox-exporter
docker exec haloticket-prometheus wget -qO- http://loki:3100/ready
docker compose --env-file haloticket-infrastructure/.env.observability -f haloticket-infrastructure/docker-observability.yml --profile plg logs -f grafana prometheus loki alloy blackbox-exporter

# 8. Chỉ dừng các container PLG để giữ nguyên các công cụ quản trị và volume.
docker compose --env-file haloticket-infrastructure/.env.observability -f haloticket-infrastructure/docker-observability.yml --profile plg --profile plg-exporters --profile plg-host stop prometheus loki grafana alloy blackbox-exporter postgres-exporter redis-exporter kafka-exporter mongodb-exporter node-exporter
```

### 10.6. Scrape Targets, Loki Labels & Provisioning Contracts

#### Dữ liệu trình diễn cho trang Admin

Live là chế độ mặc định. Để bật Demo trên Docker local, đặt `MONITORING_DEMO_ENABLED=true`
và `MONITORING_DEMO_ENVIRONMENT=local` vào `.env` backend. Đặt `VITE_MONITORING_DEMO_ENABLED=true`
vào `.env.local` của web rồi khởi động lại Vite. Chọn một kịch bản ở **Chế độ dữ liệu** trên
`/admin/monitoring`. API vẫn kiểm tra quyền quản trị, bao gồm quyền đọc và xuất nhật ký.

```powershell
docker compose up -d --build --no-deps --wait ai-assistant-service
docker compose exec -T ai-assistant-service python -m app.services.observability.demo
```

Lệnh seed có thể chạy lại. Nó chỉ thêm các kịch bản còn thiếu và giữ dữ liệu đã chỉnh. Volume
`monitoring-demo-data` lưu SQLite của sáu kịch bản `healthy`, `degraded`, `critical`,
`partial-data`, `no-data`, `ssl-warning`. Dữ liệu gồm mẫu uptime, probe latency, CPU và
HTTP/JVM trong tối đa 30 ngày, danh sách dịch vụ, log có correlation ID, chứng chỉ,
alert và lịch sử gửi. Các mốc thời gian dựa trên thời điểm tạo kịch bản.
Thao tác gửi thử, sửa quy tắc, kênh và xác nhận cảnh báo chỉ thay đổi SQLite trong Demo.
Để tắt, đặt hai cờ bật Demo về `false` và chạy lại dịch vụ web/backend. Volume vẫn giữ dữ liệu.

Để tạo số liệu Live bằng hai API công khai chỉ đọc trên Gateway local:

```powershell
python haloticket-infrastructure/observability/local_traffic.py --local --seconds 45
```

Script giới hạn 5 yêu cầu/giây, một yêu cầu đồng thời, tối đa 120 giây và có thể dừng bằng Ctrl+C.
- **Prometheus Jobs**:
  - `haloticket-spring-services`: scrapes `http://<service>:9091/actuator/prometheus` for all 10 Java services with canonical `service` and `service_kind` labels (`sample_limit: 5000`).
  - `haloticket-ai-assistant`: scrapes `http://ai-assistant-service:8089/metrics` (`service=ai-assistant-service`).
  - `haloticket-keycloak`: scrapes `http://keycloak:8080/metrics` (`service=keycloak`).
  - `haloticket-observability` & `haloticket-infra-exporters`: scrapes PLG internals and optional exporters.
  - `blackbox-http` (`http_2xx`), `blackbox-tcp` (`tcp_connect`), and `blackbox-ssl` (`https_ssl` via `observability/prometheus/targets/ssl-domains.yml`). For `notification-service`, `blackbox-http` probes `http://notification-service:9091/actuator/health/notification-storage` as the primary readiness signal, while `blackbox-http-optional` (`probe_role=delivery-health`) probes `http://notification-service:9091/actuator/health` separately so optional SMTP/mail health does not falsely mark the service `DOWN`. Blackbox is never exposed outside `haloticket-network` and never accepts browser-supplied targets.
- **Loki Labels & Parsing**:
  - Alloy (`config.alloy`) reads `/logs/*.log` read-only, collapses Java stack traces via `stage.multiline`, applies defense-in-depth JWT/Bearer/key-value secret redaction, extracts JSON payloads from both pure JSON lines (FastAPI) and Spring-Boot-prefixed JSON lines (`CorrelationFilter`) so Loki `| json | correlationId=... | requestId=... | statusCode=...` works cleanly, and falls back to plain-text regex parsing for legacy log lines.
  - Indexed Loki labels are strictly constrained to `service`, `environment`, `level`, and `job` (`filename` is dropped and `WARNING`/`FATAL`/`CRITICAL` are normalized to `WARN`/`ERROR`).
- **Grafana Provisioning**:
  - Datasources: `prometheus` (`http://prometheus:9090`, default) and `loki` (`http://loki:3100`).
  - Folder: `HaloTicket Monitoring` (`folderUid: haloticket-monitoring`, shared by dashboards and provisioned rules).
  - Dashboards: 10 JSON dashboards under `observability/grafana/dashboards/` (`ht-system-overview`, `ht-microservices-health`, `ht-http-performance`, `ht-jvm-monitoring`, `ht-ai-assistant`, `ht-database-cache`, `ht-kafka`, `ht-ssl-monitoring`, `ht-application-logs`, `ht-observability-stack`).
  - Alerting: 12 Grafana-managed baseline rules (`ht-alert-*`, `managed_by=provisioning`) covering `SERVICE_DOWN`, `DATASOURCE_DOWN`, `CPU_HIGH`, `MEMORY_HIGH`, `ERROR_RATE_HIGH`, `P95_LATENCY_HIGH`, `SSL_EXPIRY` (30d, 7d, probe failed), `DB_POOL`, `KAFKA_LAG`, and `LOG_ERROR_SPIKE`.

### 10.7. Host Capacity, Retention & Security (VPS + Caddy)
- **Resource Budgets**:
  - Core `plg` profile caps sum to **1,664 MiB RAM** (`384m` Prometheus + `384m` Loki + `640m` Grafana + `192m` Alloy + `64m` Blackbox) and **3.25 CPU**; Grafana `13.3.2` reaches ~360 MiB RSS during first-boot unified storage migration (`start_period: 90s` protects cold starts).
  - Adding `plg-exporters` adds up to **240 MiB** (`64m + 48m + 64m + 64m`).
  - **VPS Headroom Pre-Check (2 GB–4 GB warning)**: If your VPS already runs all 13+ application containers (~3.55 GB cap in `DEPLOYMENT.md`), inspect actual free RAM (`free -h` and `docker stats --no-stream`) and ensure at least **1.5 GB free RAM + Swap headroom** before starting `plg` on the same host (or reduce `PROMETHEUS_MEMORY_LIMIT` / `LOKI_MEMORY_LIMIT` to `256m`, `GRAFANA_MEMORY_LIMIT` to `512m`, and `PROMETHEUS_RETENTION_TIME=15d` / `LOKI_RETENTION_PERIOD=336h`). An **8 GB RAM / 4 vCPU** host is recommended to run both application and PLG stacks comfortably.
- **Reverse Proxy**: Front `127.0.0.1:3001` with Caddy v2 on a dedicated admin subdomain using `haloticket-infrastructure/observability/caddy/Caddyfile.grafana.example`. Set `GRAFANA_ROOT_URL=https://grafana.haloticket.vn` and `GRAFANA_COOKIE_SECURE=true`. Keep anonymous access disabled (`GF_AUTH_ANONYMOUS_ENABLED=false`).

### 10.8. Backup, Rollback & Windows Limitations
- **Backup Persistent Volumes** (example for `haloticket-grafana-data`, `haloticket-prometheus-data`, `haloticket-loki-data`, `haloticket-alloy-data`):
  ```bash
  # Dừng Grafana, Prometheus và Loki trong thời gian ngắn hoặc chụp bản sao lúc hệ thống rảnh.
  docker run --rm -v haloticket-grafana-data:/data:ro -v "$(pwd)/runtime-backups:/backup" alpine:3.20 tar czf /backup/grafana-data-$(date +%Y%m%d).tgz -C /data .
  docker run --rm -v haloticket-prometheus-data:/data:ro -v "$(pwd)/runtime-backups:/backup" alpine:3.20 tar czf /backup/prometheus-data-$(date +%Y%m%d).tgz -C /data .
  docker run --rm -v haloticket-loki-data:/data:ro -v "$(pwd)/runtime-backups:/backup" alpine:3.20 tar czf /backup/loki-data-$(date +%Y%m%d).tgz -C /data .
  ```
- **Safe Rollback**:
  1. To stop/remove ONLY PLG services without affecting legacy GUIs (`pgadmin`, `kafka-ui`, `redis-insight`), application containers, or collected volumes (never run project-wide `down`):
     ```bash
     docker compose --env-file haloticket-infrastructure/.env.observability -f haloticket-infrastructure/docker-observability.yml --profile plg --profile plg-exporters --profile plg-host stop prometheus loki grafana alloy blackbox-exporter postgres-exporter redis-exporter kafka-exporter mongodb-exporter node-exporter
     docker compose --env-file haloticket-infrastructure/.env.observability -f haloticket-infrastructure/docker-observability.yml --profile plg --profile plg-exporters --profile plg-host rm -f prometheus loki grafana alloy blackbox-exporter postgres-exporter redis-exporter kafka-exporter mongodb-exporter node-exporter
     ```
  2. To disable only outbound alert webhook delivery: clear `MONITORING_WEBHOOK_TOKEN=` in `.env.observability` and recreate Grafana (`up -d --no-deps grafana`); `contact-points-inactive.yml` removes the provisioned contact point automatically.
  3. Never run `docker compose down -v` or remove `haloticket-service-logs`.
- **Windows Docker Desktop Limitations**:
  - `node-exporter` (`--profile plg-host`) reads `/proc`, `/sys`, and `/` inside Docker Desktop's **Linux WSL2 VM**, NOT the Windows host OS.
  - Because `haloticket-service-logs` is a Docker named volume, Alloy reads it inside Linux cleanly without Windows NTFS bind-mount permission issues. Config bind mounts (`:ro`) work on Windows Docker Desktop; ensure line endings stay LF (`.yml`, `.alloy`, `.json`).
  - Grafana binds `127.0.0.1:${GRAFANA_PORT:-3001}` on Windows host loopback; it is not reachable from LAN without explicitly changing `GRAFANA_BIND_ADDRESS`.
