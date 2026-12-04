"""Sinh dữ liệu trình diễn cố định theo seed, hoàn toàn tách khỏi nguồn giám sát thật."""

from datetime import datetime, timedelta, timezone
from math import sin
from random import Random

from .service import CHECKS, INVENTORY

SCENARIOS = ("healthy", "degraded", "critical", "partial-data", "no-data", "ssl-warning")
DOMAINS = ("tickets.example.test", "api.example.test")
MIB = 1024 * 1024
ENDPOINTS = (
    ("api-gateway", "GET", "/api/events"),
    ("event-service", "GET", "/api/events/search"),
    ("event-service", "GET", "/api/events/{id}"),
    ("event-service", "GET", "/api/events/categories"),
    ("event-service", "GET", "/api/events/trending-searches"),
    ("booking-service", "GET", "/api/bookings/{id}"),
    ("booking-service", "POST", "/api/bookings"),
    ("booking-service", "GET", "/api/bookings/by-code/{bookingCode}"),
    ("payment-service", "GET", "/api/payments/verify/{bookingId}"),
    ("payment-service", "POST", "/api/payments"),
    ("ticket-service", "GET", "/api/tickets/seat-status"),
    ("ticket-service", "GET", "/api/tickets/types/{id}"),
    ("ticket-service", "GET", "/api/tickets/types/showtime/{showtimeId}"),
    ("ticket-service", "GET", "/api/tickets/seat-layouts/event/{eventId}"),
)
RULES = (
    ("CPU_HIGH", "CPU vượt 85%", "booking-service", 85, "high"),
    ("MEMORY_HIGH", "JVM heap vượt 85%", "ticket-service", 85, "warning"),
    ("P95_LATENCY_HIGH", "Độ trễ API Gateway cao", "api-gateway", 500, "high"),
    ("ERROR_RATE_HIGH", "Tỷ lệ HTTP 5xx cao", "payment-service", 5, "critical"),
    ("SERVICE_DOWN", "Dịch vụ ngừng hoạt động", "booking-service", 1, "critical"),
    ("SSL_EXPIRY", "Chứng chỉ sắp hết hạn", None, 15, "warning"),
    ("SSL_EXPIRY", "Chứng chỉ hết hạn", None, 0, "critical"),
    ("LOG_ERROR_SPIKE", "Log ERROR tăng đột biến", "api-gateway", 10, "high"),
    ("KAFKA_LAG", "Kafka consumer lag cao", None, 1500, "warning"),
    ("DB_POOL", "Hàng đợi kết nối PostgreSQL cao", "event-service", 10, "warning"),
    ("DATASOURCE_DOWN", "Nguồn dữ liệu giám sát gián đoạn", "loki", 1, "critical"),
    ("SERVICE_DOWN", "Endpoint không phản hồi", "ai-assistant-service", 1, "high"),
)


def iso(stamp):
    return datetime.fromtimestamp(stamp, timezone.utc).isoformat()


def rounded(value):
    return round(value, 2)


def metrics(scenario, anchor, rng):
    if scenario == "no-data":
        return
    # Lưu mỗi 5 phút trong 30 ngày để cả ba khoảng hiển thị đều có dữ liệu.
    for offset in range(30 * 24 * 60, -1, -5):
        tick = -offset / 60
        daily = sin(tick * 0.26)
        wave = sin(tick * 0.84)
        peak = max(0, 1 - abs(offset - 6 * 60) / 180)
        incident = scenario in {"degraded", "critical"}
        requests = max(8, 115 + 33 * daily + 12 * wave + 53 * peak + rng.uniform(-6, 6))
        avg = max(25, 82 + 12 * daily + 11 * wave + (62 if incident else 35) * peak)
        errors = 0.35 + 0.25 * (1 + wave) + (13 if scenario == "critical" else 3) * peak
        outage = scenario == "critical" and (offset <= 40 or 11_040 <= offset < 11_200)
        outage |= scenario == "degraded" and 10_800 <= offset < 10_880
        missing = scenario == "partial-data" and 480 < offset % 1440 < 780
        row = {
            "timestamp": iso(anchor - offset * 60),
            "uptimePct": None if missing else 0 if outage else 100,
            "latencyMs": None if missing else rounded(30 + daily * 9 + wave * 5 + peak * 28),
            "requestRatePerMinute": None if missing else rounded(requests),
            "errorRatePct": None if missing else rounded(errors),
            "avgLatencyMs": None if missing else rounded(avg),
            "p50LatencyMs": None if missing else rounded(avg * .77),
            "p95LatencyMs": None if missing else rounded(avg * 1.88),
            "p99LatencyMs": None if missing else rounded(avg * 2.64),
            "jvmHeapPct": None if missing else rounded(59 + 9 * daily + 6 * peak),
            "cpuPct": None if missing else rounded(5.3 + 2.2 * daily + 1.4 * wave + 2 * peak),
        }
        yield anchor - offset * 60, row


def snapshot(scenario, anchor, rng):
    timestamp = iso(anchor)
    services = []
    for index, (name, (kind, port, registered)) in enumerate(INVENTORY.items()):
        status = "UP"
        if (scenario == "no-data" or scenario == "partial-data" and index % 4 == 0
                or scenario == "degraded" and name == "blackbox-exporter"):
            status = "UNKNOWN"
        elif scenario == "critical" and name == "booking-service":
            status = "DOWN"
        elif scenario == "degraded" and name == "ai-assistant-service":
            status = "DEGRADED"
        if not registered:
            eureka = "NOT_APPLICABLE"
        elif status == "UNKNOWN":
            eureka = "UNKNOWN"
        else:
            eureka = "REGISTERED" if status == "UP" else "NOT_REGISTERED"
        cpu = rounded(2.4 + rng.uniform(0, 6))
        if scenario == "degraded" and name == "booking-service":
            cpu = 92.4
        known = status in {"UP", "DEGRADED"}
        services.append(dict(id=name, name=name, kind=kind, status=status, eurekaStatus=eureka,
                             scrapeStatus="UP" if known else status, endpointStatus="UP" if known else status,
                             port=port, instance=name + ":demo" if known else None,
                             cpuPct=cpu if known else None, memoryBytes=(128 + index * 21) * MIB
                             if known and scenario != "partial-data" else None,
                             memoryMaxBytes=(384 + index * 32) * MIB if known and scenario != "partial-data" else None,
                             latencyMs=(503 if status == "DEGRADED" else round(rng.uniform(18, 52)
                                        if kind in {"service", "gateway"} else rng.uniform(2, 12))) if known else None,
                             uptimeSeconds=129600 + index * 3900 if known else None,
                             updatedAt=timestamp if status != "UNKNOWN" else None))
    rules = [dict(id=f"demo-rule-{i}", name=name, signal=signal, serviceId=service, threshold=threshold,
                  durationSeconds=300, intervalSeconds=60, cooldownSeconds=300, severity=severity,
                  channelIds=["email", "telegram"], enabled=True, managed=False)
             for i, (signal, name, service, threshold, severity) in enumerate(RULES)]
    chosen = {"degraded": [0, 2, 7, 8], "critical": [2, 3, 4, 7, 8, 10, 11],
              "ssl-warning": [5, 6], "partial-data": [10]}.get(scenario, [])
    alerts = [dict(id=f"demo-alert-{i}", ruleId=rules[i]["id"], name=rules[i]["name"],
                   serviceId=rules[i]["serviceId"], severity=rules[i]["severity"],
                   message="Đã vượt ngưỡng trong kịch bản trình diễn",
                   value=rules[i]["threshold"] + 4, status="FIRING" if pos < len(chosen) - 1 else "PENDING",
                   startedAt=iso(anchor - 3000 - pos * 720), updatedAt=iso(anchor - 110 - pos * 270),
                   acknowledgedAt=None, canAcknowledge=True)
              for pos, i in enumerate(chosen)]
    if scenario != "no-data":
        alerts.append(dict(id="demo-alert-resolved", ruleId=rules[7]["id"], name="Mức lỗi đã trở về bình thường",
                           serviceId="api-gateway", severity="info", status="RESOLVED", value=0,
                           message="Kịch bản khôi phục lưu lượng", startedAt=iso(anchor - 5200),
                           updatedAt=iso(anchor - 3900), acknowledgedAt=None, canAcknowledge=False))
    channels = [dict(id=key, type=key.upper(), label=name, recipients=[recipient], enabled=key != "zalo",
                     status="VERIFICATION_PENDING" if key == "zalo" else "CONNECTED")
                for key, name, recipient in (("email", "Email", "ops@example.test"),
                                              ("telegram", "Telegram", "@haloticket_demo"),
                                              ("zalo", "Zalo", "demo-recipient"))]
    deliveries = []
    if scenario != "no-data":
        reference = [row for row in alerts]
        for i in range(20):
            channel, alert = channels[i % len(channels)], reference[i % len(reference)]
            deliveries.append(dict(id=f"demo-delivery-{i}", channelId=channel["id"], alertId=alert["id"],
                                   channelType=channel["type"], message=alert["name"],
                                   status=("SENT", "PROCESSING", "FAILED", "RETRYING")[i % 4],
                                   createdAt=iso(anchor - (i + 1) * 60), updatedAt=iso(anchor - (i + 1) * 60)))
    certs = []
    if scenario != "no-data":
        for i, domain in enumerate(DOMAINS):
            days = (10, -1)[i] if scenario == "ssl-warning" else (70, 69)[i]
            certs.append(dict(domain=domain, issuer="HaloTicket Demo CA", protocol="TLSv1.3",
                              issuedAt=iso(anchor - 20 * 86400), expiresAt=iso(anchor + days * 86400),
                              checkedAt=timestamp))
    history = [dict(row, checkedAt=iso(anchor - day * 43200 - i * 780))
               for day in range(8) for i, row in enumerate(certs)]
    endpoint_rows = []
    if scenario != "no-data":
        for service, method, endpoint in ENDPOINTS:
            hits = rng.randint(60, 480)
            failures = rng.randint(0, hits // 23)
            endpoint_rows.append(dict(serviceId=service, method=method, endpoint=endpoint, requestCount=hits,
                                      p95LatencyMs=rng.randint(120, 545), errorRatePct=rounded(failures / hits * 100)))
        endpoint_rows.sort(key=lambda row: -row["p95LatencyMs"])
    stack = [dict(id=key, name=name, checkedAt=timestamp,
                  status="NOT_CONFIGURED" if scenario == "no-data" else
                  "DISCONNECTED" if scenario == "partial-data" and key == "loki" else "CONNECTED")
             for key, (name, _) in CHECKS.items()]
    return dict(services=services, obs=stack, rules=rules, alerts=alerts, channels=channels,
                deliveries=deliveries, certs=certs, history=history, endpoints=endpoint_rows)


def events(scenario, anchor, rng):
    if scenario == "no-data":
        return
    levels = ["INFO"] * 320 + ["WARN"] * 18 + ["ERROR"] * 6 + ["AUDIT"] * 42
    rng.shuffle(levels)
    for index, level in enumerate(levels):
        stamp = anchor - (index + 1) * 2
        service, method, path = ENDPOINTS[index % len(ENDPOINTS)]
        if index < 3 and scenario in {"degraded", "critical"}:
            service, method, path = ("api-gateway", "booking-service", "payment-service")[index], "POST", "/api/bookings"
            level = "ERROR" if index != 1 else "WARN"
        status = {"ERROR": 503, "WARN": 429}.get(level, 200)
        message = {"ERROR": "Upstream không phản hồi trong thời gian cho phép",
                   "WARN": "Thời gian phản hồi vượt ngưỡng kiểm tra",
                   "INFO": "Yêu cầu đã được xử lý", "AUDIT": "Quản trị viên demo cập nhật cấu hình"}[level]
        correlation = "demo-trace-booking" if index < 3 else f"demo-trace-{index // 3}"
        source = "audit" if level == "AUDIT" else "loki"
        yield stamp, dict(id=f"demo-log-{index}", timestamp=iso(stamp), service=service, level=level,
                          correlationId=correlation, requestId=f"demo-request-{index}", message=message,
                          source=source, endpoint=path, method=method, httpStatus=status,
                          logger="demo.monitoring", operator="demo-operator" if level == "AUDIT" else None,
                          ipAddress="192.0.2.18",
                          raw=dict(level=level, service=service, correlationId=correlation, message=message,
                                   durationMs=rng.randint(200, 620) if status >= 400 else rng.randint(12, 110)))


def seeded(scenario, anchor, seed):
    rng = Random(f"{seed}/{scenario}")
    return snapshot(scenario, anchor, rng), metrics(scenario, anchor, rng), events(scenario, anchor, rng)
