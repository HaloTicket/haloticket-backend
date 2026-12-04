"""Kho SQLite riêng cho dữ liệu trình diễn và các thao tác mô phỏng."""

from contextlib import closing
from datetime import datetime, timezone
import json
from pathlib import Path
import sqlite3
from statistics import mean
from uuid import uuid4

from .alerts import SIGNALS
from .clients import Reading, response
from .demo_seed import DOMAINS, MIB, SCENARIOS, iso, seeded
from .logs import NANOSECONDS, bounds
from .service import ESSENTIAL, RANGES, performance_window

ACTIVE = {"FIRING", "PENDING"}
DEMO_ENVIRONMENTS = {"local", "development", "test", "demo"}


class DemoStore:
    def __init__(self, path, seed):
        if not path or path == ":memory:":
            raise ValueError("Demo requires a separate on-disk database")
        self.path, self.seed = Path(path), seed
        self.path.parent.mkdir(parents=True, exist_ok=True)
        with closing(self.connect()) as conn:
            conn.executescript("""
                CREATE TABLE IF NOT EXISTS dataset (
                    scenario TEXT PRIMARY KEY, anchor INTEGER NOT NULL, body TEXT NOT NULL
                );
                CREATE TABLE IF NOT EXISTS samples (
                    scenario TEXT NOT NULL, stamp INTEGER NOT NULL, body TEXT NOT NULL,
                    PRIMARY KEY (scenario, stamp)
                ) WITHOUT ROWID;
                CREATE TABLE IF NOT EXISTS entries (
                    scenario TEXT NOT NULL, stamp INTEGER NOT NULL, body TEXT NOT NULL,
                    PRIMARY KEY (scenario, stamp)
                ) WITHOUT ROWID;
            """)

    def connect(self):
        return sqlite3.connect(self.path, timeout=10)

    def seed_all(self):
        for scenario in SCENARIOS:
            self.session(scenario)

    def session(self, scenario):
        if scenario not in SCENARIOS:
            raise ValueError("Unknown monitoring scenario")
        with closing(self.connect()) as conn, conn:
            dataset = conn.execute("SELECT anchor, body FROM dataset WHERE scenario=?", (scenario,)).fetchone()
            if dataset is None:
                conn.execute("BEGIN IMMEDIATE")
                dataset = conn.execute("SELECT anchor, body FROM dataset WHERE scenario=?", (scenario,)).fetchone()
                if dataset is None:
                    anchor = int(datetime.now(timezone.utc).timestamp())
                    snapshot, metrics, entries = seeded(scenario, anchor, self.seed)
                    dataset = anchor, json.dumps(snapshot, ensure_ascii=False)
                    conn.execute("INSERT INTO dataset VALUES (?, ?, ?)", (scenario, *dataset))
                    for statement, rows in (("INSERT INTO samples VALUES (?, ?, ?)", metrics),
                                            ("INSERT INTO entries VALUES (?, ?, ?)", entries)):
                        conn.executemany(statement, ((scenario, stamp, json.dumps(body, ensure_ascii=False))
                                                     for stamp, body in rows))
        return DemoSession(self, scenario, dataset[0], json.loads(dataset[1]))


def setup(settings):
    if not settings.monitoring_demo_enabled or settings.monitoring_demo_environment not in DEMO_ENVIRONMENTS:
        return None
    return DemoStore(settings.monitoring_demo_db_path, settings.monitoring_demo_seed)


def average(rows, key):
    values = [row[key] for row in rows if row.get(key) is not None]
    return round(mean(values), 2) if values else None


def cert_at(row, stamp):
    days = int((datetime.fromisoformat(row["expiresAt"]).timestamp() - stamp) // 86400)
    return {**row, "daysRemaining": days,
            "status": "EXPIRED" if days < 0 else "EXPIRING" if days < 15 else "ACTIVE_VALID"}


class DemoSession:
    def __init__(self, store, scenario, anchor, data):
        self.store, self.scenario, self.anchor, self.data = store, scenario, anchor, data

    def envelope(self, data, *, coverage=None, status=None):
        stamp = iso(self.anchor)
        status = status or ("NO_DATA" if self.scenario == "no-data" else
                            "PARTIAL_DATA" if self.scenario == "partial-data" else "CONNECTED")
        return response(data, (Reading(None, "demo-db", "CONNECTED", stamp, stamp),),
                        status=status, coverage=coverage)

    def rows(self, key):
        rows = self.data[key]
        if key == "rules":
            rows = [dict(row, datasource="loki" if row["signal"] == "LOG_ERROR_SPIKE" else "prometheus",
                         comparison=SIGNALS[row["signal"]][1]) for row in rows]
        return self.envelope(rows)

    def _samples(self, period, start=None, end=None):
        if start is not None or end is not None:
            left, right, _ = performance_window(period, start, end)
            start, end = int(left.timestamp()), int(right.timestamp())
        else:
            start, end = self.anchor - RANGES[period][0], self.anchor
        with closing(self.store.connect()) as conn:
            records = conn.execute(
                "SELECT body FROM samples WHERE scenario=? AND stamp>? AND stamp<=? ORDER BY stamp",
                (self.scenario, start, end),
            )
            return [json.loads(body) for (body,) in records]

    def uptime(self, period, service_id=None):
        values = self._samples(period)
        if service_id and not any(row["id"] == service_id for row in self.data["services"]):
            return self.envelope(dict(uptimePct=None, coverage=0, series=[]), coverage=0, status="NO_DATA")
        if service_id not in (None, "booking-service"):
            values = [dict(row, uptimePct=100 if row["uptimePct"] is not None else None) for row in values]
        expected = RANGES[period][0] / 300
        coverage = min(1, sum(row["uptimePct"] is not None for row in values) / expected)
        groups = self._groups(values)
        series = [dict(timestamp=group[-1]["timestamp"], uptimePct=average(group, "uptimePct"),
                       latencyMs=average(group, "latencyMs"), cpuPct=average(group, "cpuPct"))
                  for group in groups]
        data = dict(uptimePct=average(values, "uptimePct"), coverage=coverage, series=series)
        return self.envelope(data, coverage=coverage, status="NO_DATA" if not values else
                             "PARTIAL_DATA" if coverage < 1 else "CONNECTED")

    @staticmethod
    def _groups(rows):
        # Giới hạn số điểm trả về để biểu đồ 30 ngày vẫn mượt trên máy local.
        length = max(1, (len(rows) + 479) // 480)
        return [rows[i:i + length] for i in range(0, len(rows), length)]

    def endpoints(self, service_id=None):
        rows = self.data["endpoints"]
        return self.envelope([row for row in rows if not service_id or row["serviceId"] == service_id])

    def performance(self, period, service_id=None, start=None, end=None):
        values = self._samples(period, start, end)
        resources = [row for row in self.data["services"] if not service_id or row["id"] == service_id]
        jvm = service_id is None or any(row["kind"] in {"gateway", "service", "discovery"}
                                       and row["id"] != "ai-assistant-service" for row in resources)
        keys = ("requestRatePerMinute", "errorRatePct", "avgLatencyMs", "p50LatencyMs",
                "p95LatencyMs", "p99LatencyMs", "jvmHeapPct")
        factor = 1 if not service_id else .18

        def combined(group):
            row = {key: average(group, key) for key in keys}
            traffic = [point for point in group if point["requestRatePerMinute"] is not None]
            total = sum(point["requestRatePerMinute"] for point in traffic)
            if total > 0:
                row["errorRatePct"] = round(sum(point["requestRatePerMinute"] * point["errorRatePct"]
                                                for point in traffic) / total, 2)
                row["requestRatePerMinute"] = round(row["requestRatePerMinute"] * factor, 2)
            if not jvm:
                row["jvmHeapPct"] = None
            return row

        data = combined(values)
        heap = data["jvmHeapPct"]
        maximum = (1800 if service_id is None else 256) * MIB
        data.update(series=[dict(combined(group), timestamp=group[-1]["timestamp"]) for group in self._groups(values)],
                    resources=resources, endpoints=self.endpoints(service_id)["data"],
                    jvm=dict(heapUsedBytes=round(heap / 100 * maximum), heapMaxBytes=maximum,
                             nonHeapUsedBytes=448 * MIB if not service_id else 92 * MIB,
                             threadCount=246 if not service_id else 36, gcCount=324)
                    if heap is not None else None,
                    infrastructure=dict(postgresConnections=74, dbPoolActive=18, dbPoolPending=1, redisMemoryBytes=98*MIB,
                                        redisHitRatePct=95.8, mongoOperationsPerSecond=22.3,
                                        kafkaMaxConsumerLag=1627 if self.scenario == "critical" else 48)
                    if values else None)
        return self.envelope(data, status=None if values else "NO_DATA")

    def _logs(self, filters):
        fallback = datetime.fromtimestamp(self.anchor, timezone.utc)
        start, end = bounds(filters.period, filters.start, filters.end or fallback)
        with closing(self.store.connect()) as conn:
            records = conn.execute(
                "SELECT stamp, body FROM entries WHERE scenario=? AND stamp>? AND stamp<=? ORDER BY stamp DESC",
                (self.scenario, start // NANOSECONDS, end // NANOSECONDS),
            ).fetchall()
        result = []
        query = filters.query.casefold()
        for stamp, body in records:
            row = json.loads(body)
            if filters.source == "audit" and row["source"] != "audit":
                continue
            if filters.source in {"application", "infrastructure"}:
                kind = next(entry["kind"] for entry in self.data["services"] if entry["id"] == row["service"])
                is_app = kind in {"gateway", "service", "discovery"}
                if row["source"] == "audit" or is_app != (filters.source == "application"):
                    continue
            if ((filters.service and filters.service != row["service"])
                    or (filters.level and filters.level != row["level"])
                    or (filters.correlation and filters.correlation != row["correlationId"])
                    or (filters.request_id and filters.request_id != row["requestId"])
                    or (filters.http_status and filters.http_status != row["httpStatus"])
                    or (query and query not in " ".join((row["message"], row["correlationId"], row["service"])).casefold())):
                continue
            result.append((stamp * NANOSECONDS, row))
        return result

    def log_page(self, filters):
        rows = [(stamp, row) for stamp, row in self._logs(filters) if filters.cursor is None or stamp < filters.cursor]
        page = rows[:filters.limit]
        return self.envelope(dict(entries=[row for _, row in page],
                                  nextCursor=str(page[-1][0]) if len(rows) > len(page) else None))

    def log_statistics(self, filters):
        levels = {key: 0 for key in ("INFO", "WARN", "ERROR", "AUDIT", "DEBUG", "TRACE")}
        rows = self._logs(filters)
        for _, row in rows:
            levels[row["level"]] += 1
        return self.envelope(dict(total=len(rows), levels=levels))

    def ssl(self, period=None):
        key = "history" if period else "certs"
        rows = [cert_at(row, datetime.fromisoformat(row["checkedAt"]).timestamp()) for row in self.data[key]
                if not period or datetime.fromisoformat(row["checkedAt"]).timestamp() >= self.anchor - RANGES[period][0]]
        return self.envelope(sorted(rows, key=lambda row: row["checkedAt"], reverse=True))

    def active(self):
        return self.envelope([row for row in self.data["alerts"] if row["status"] in ACTIVE and not row["acknowledgedAt"]])

    def overview(self):
        rows = self.data["services"]
        active = self.active()["data"]
        uptime = self.uptime("30d")["data"]
        errors = self._logs_for_overview()
        health = "DEGRADED" if any(row["status"] in {"DOWN", "DEGRADED"} for row in rows) else (
            "UNKNOWN" if any(row["status"] == "UNKNOWN" for row in rows) else "HEALTHY")
        return self.envelope(dict(health=health, servicesTotal=len(rows),
                                  servicesUp=sum(row["status"] == "UP" for row in rows),
                                  servicesDown=sum(row["status"] == "DOWN" for row in rows),
                                  servicesDegraded=sum(row["status"] == "DEGRADED" for row in rows),
                                  servicesUnknown=sum(row["status"] == "UNKNOWN" for row in rows),
                                  avgLatencyMs=average([row for row in rows if row["id"] in ESSENTIAL], "latencyMs"),
                                  avgCpuPct=average(rows, "cpuPct"), uptimePct=uptime["uptimePct"] if uptime["coverage"] == 1 else None,
                                  historyCoverage30d=uptime["coverage"],
                                  errorCount=errors, sslValid=sum(row["status"] == "ACTIVE_VALID" for row in self.ssl()["data"]),
                                  alertsOpen=len(active), services=rows, observability=self.data["obs"],
                                  alerts=active, grafanaUrl=None))

    def _logs_for_overview(self):
        with closing(self.store.connect()) as conn:
            return conn.execute(
                "SELECT count(*) FROM entries WHERE scenario=? AND stamp>? AND json_extract(body,'$.level')='ERROR'",
                (self.scenario, self.anchor - 86400),
            ).fetchone()[0]

    def mutate(self, action, value=None, identifier=None):
        # Chỉ cập nhật bản snapshot của kịch bản đang chọn, không gọi Grafana hay Notification Service.
        with closing(self.store.connect()) as conn, conn:
            conn.execute("BEGIN IMMEDIATE")
            body, = conn.execute("SELECT body FROM dataset WHERE scenario=?", (self.scenario,)).fetchone()
            self.data = data = json.loads(body)
            stamp = datetime.now(timezone.utc).replace(microsecond=0)
            when = stamp.isoformat()
            if action == "ssl":
                domain = value.strip().lower().rstrip(".")
                if domain not in DOMAINS:
                    raise ValueError("DOMAIN_NOT_ALLOWED")
                base = next((row for row in data["certs"] if row["domain"] == domain), None)
                if base is None:
                    raise LookupError
                base["checkedAt"] = when
                result = cert_at(base, stamp.timestamp())
                data["history"] = [dict(base), *data["history"]][:100]
            elif action == "channels":
                by_id = {row["id"]: row for row in data["channels"]}
                for row in value:
                    by_id[row["id"]].update(row, status="CONNECTED" if row["enabled"] and row["recipients"] else "DISABLED")
                result = data["channels"]
            elif action == "test":
                channel = next(row for row in data["channels"] if row["id"] == identifier)
                result = dict(id=f"demo-{uuid4().hex}", channelId=identifier, channelType=channel["type"],
                              message="Gửi thử mô phỏng", createdAt=when, updatedAt=when,
                              status="SENT" if channel["enabled"] and channel["recipients"] else "FAILED")
                data["deliveries"] = [result, *data["deliveries"]][:100]
            elif action == "ack":
                result = next((row for row in data["alerts"] if row["id"] == identifier and row["canAcknowledge"]), None)
                if result is None:
                    raise LookupError
                result["acknowledgedAt"] = result["acknowledgedAt"] or when
            elif action == "create":
                result = dict(value, id=f"demo-{uuid4().hex}", managed=False)
                data["rules"].append(result)
            else:
                rule = next((row for row in data["rules"] if row["id"] == identifier), None)
                if rule is None:
                    raise LookupError
                if action == "delete":
                    data["rules"].remove(rule)
                    data["alerts"] = [row for row in data["alerts"] if row["ruleId"] != identifier]
                    result = None
                elif action == "update":
                    rule.update(value)
                    result = rule
                else:
                    raise ValueError("Unsupported demo operation")
            conn.execute("UPDATE dataset SET body=? WHERE scenario=?", (json.dumps(data, ensure_ascii=False), self.scenario))
        return self.envelope(result, status="CONNECTED")


if __name__ == "__main__":
    from app.core.config import settings

    store = setup(settings)
    if store is None:
        raise SystemExit("Demo storage is disabled")
    store.seed_all()
    print(f"Đã chuẩn bị {len(SCENARIOS)} kịch bản trong SQLite.")
