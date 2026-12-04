"""Trạng thái giám sát và hàng đợi lệnh điều khiển dịch vụ."""

import json
import os
import re
import sqlite3
from contextlib import contextmanager
from datetime import datetime, timezone
from pathlib import Path
from tempfile import NamedTemporaryFile
from time import time
from uuid import uuid4

RESTARTABLE_SERVICES = (
    "ai-assistant-service", "api-gateway", "booking-service", "discovery-server",
    "event-service", "marketplace-service", "media-service", "notification-service",
    "payment-service", "ticket-service", "user-service",
    "alloy", "blackbox-exporter", "grafana", "loki", "prometheus",
)
# Giữ đường điều khiển hoạt động để Admin có thể gửi lệnh bật lại.
POWER_CONTROL_SERVICES = frozenset(RESTARTABLE_SERVICES) - {
    "ai-assistant-service", "api-gateway", "discovery-server",
}
SERVICE_ACTIONS = frozenset({"restart", "start", "stop"})
RUNNER_FRESH_SECONDS = 12
REQUEST_TTL_SECONDS = 30
LEASE_SECONDS = 100
COOLDOWN_SECONDS = 60
RETENTION_SECONDS = 24 * 60 * 60
RUNNER_API_PREFIX = "/api/internal/monitoring-runner"
_RUNNER_TOKEN = re.compile(r"[A-Za-z0-9_-]{43,128}")


class OperationError(Exception):
    def __init__(self, status, code):
        super().__init__(code)
        self.status, self.code = status, code


def restart_runner_token():
    token = os.getenv("MONITORING_RUNNER_TOKEN", "")
    return token if _RUNNER_TOKEN.fullmatch(token) else None


def _control_path(settings):
    configured = os.getenv("MONITORING_CONTROL_PATH")
    return Path(configured) if configured else Path(settings.monitoring_demo_db_path).with_name("monitoring-control.json")


def control_state(settings):
    if not settings.monitoring_enabled:
        return False, "deployment-disabled"
    try:
        state = json.loads(_control_path(settings).read_text(encoding="utf-8"))
        if type(state["enabled"]) is not bool or not isinstance(state["generation"], str) or not state["generation"]:
            raise ValueError("Invalid monitoring control file")
        return state["enabled"], state["generation"]
    except FileNotFoundError:
        return True, "default"
    except (OSError, ValueError, TypeError, KeyError):
        return False, "unavailable"


def monitoring_enabled(settings):
    return control_state(settings)[0]


def set_monitoring_enabled(settings, enabled):
    if not settings.monitoring_enabled:
        raise OperationError(409, "MONITORING_DEPLOYMENT_DISABLED")
    current, generation = control_state(settings)
    if current == enabled and generation != "unavailable":
        return False
    path = _control_path(settings)
    temporary = None
    try:
        path.parent.mkdir(parents=True, exist_ok=True)
        # Đổi tên nguyên tử để tiến trình khác luôn đọc được một trạng thái hoàn chỉnh.
        with NamedTemporaryFile(mode="w", encoding="utf-8", dir=path.parent, delete=False) as stream:
            temporary = Path(stream.name)
            json.dump({"enabled": enabled, "generation": uuid4().hex}, stream)
            stream.flush()
            os.fsync(stream.fileno())
        temporary.replace(path)
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)
    return True


def _timestamp(value):
    return datetime.fromtimestamp(value, timezone.utc).isoformat() if value is not None else None


def _job(row):
    return {
        "id": row["id"], "serviceId": row["service_id"], "status": row["status"],
        "action": row["action"] if "action" in row.keys() else "restart",
        "requestedAt": _timestamp(row["requested_at"]), "startedAt": _timestamp(row["started_at"]),
        "finishedAt": _timestamp(row["finished_at"]), "code": row["code"],
    }


class RestartQueue:
    def __init__(self, settings):
        self.settings = settings
        self.path = _control_path(settings).with_name("monitoring-restarts.sqlite3")

    @contextmanager
    def _connection(self, *, initialize=False, write=True):
        if initialize:
            self.path.parent.mkdir(parents=True, exist_ok=True)
        connection = sqlite3.connect(self.path, timeout=2, isolation_level=None)
        connection.row_factory = sqlite3.Row
        try:
            connection.execute("BEGIN IMMEDIATE" if write else "BEGIN")
            if initialize:
                connection.execute("""
                    CREATE TABLE IF NOT EXISTS runner (
                        singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
                        id TEXT NOT NULL, service_ids TEXT NOT NULL, seen_at REAL NOT NULL
                    )
                """)
                connection.execute("""
                    CREATE TABLE IF NOT EXISTS restarts (
                        id TEXT PRIMARY KEY, service_id TEXT NOT NULL, status TEXT NOT NULL,
                        requested_at REAL NOT NULL, started_at REAL, finished_at REAL, code TEXT,
                        generation TEXT NOT NULL, runner_id TEXT NOT NULL
                    )
                """)
                if connection.execute("PRAGMA user_version").fetchone()[0] == 0:
                    # Bản ghi và heartbeat cũ chỉ từng hỗ trợ khởi động lại.
                    connection.execute("ALTER TABLE restarts ADD COLUMN action TEXT NOT NULL DEFAULT 'restart'")
                    connection.execute("ALTER TABLE runner ADD COLUMN power_control INTEGER NOT NULL DEFAULT 0")
                    connection.execute("PRAGMA user_version = 1")
            yield connection
            connection.commit()
        finally:
            connection.close()

    @staticmethod
    def _runner(connection, now):
        return connection.execute(
            "SELECT * FROM runner WHERE singleton = 1 AND seen_at BETWEEN ? AND ?",
            (now - RUNNER_FRESH_SECONDS, now),
        ).fetchone()

    @staticmethod
    def _expire(connection, now, generation):
        connection.execute("""
            UPDATE restarts SET status = 'EXPIRED', finished_at = ?, code = CASE
                WHEN generation <> ? THEN 'MONITORING_STATE_CHANGED'
                ELSE 'RESTART_REQUEST_EXPIRED'
            END
            WHERE status = 'QUEUED' AND (generation <> ? OR requested_at <= ?)
        """, (now, generation, generation, now - REQUEST_TTL_SECONDS))
        # Không phát lại lệnh đã được runner nhận, kể cả khi chưa có kết quả.
        connection.execute("""
            UPDATE restarts SET status = 'FAILED', finished_at = ?, code = 'RESTART_RESULT_UNKNOWN'
            WHERE status = 'RUNNING' AND started_at <= ?
        """, (now, now - LEASE_SECONDS))

    def capabilities(self, *, power=False):
        if not self.path.is_file():
            return []
        with self._connection(write=False) as connection:
            runner = self._runner(connection, time())
            if not runner:
                return []
            advertised = runner["service_ids"].split(",")
            if power:
                if "power_control" not in runner.keys() or not runner["power_control"]:
                    return []
                return [service for service in advertised if service in POWER_CONTROL_SERVICES]
            return advertised

    def enqueue(self, service_id, action="restart"):
        if action not in SERVICE_ACTIONS:
            raise OperationError(422, "INVALID_SERVICE_ACTION")
        supported = RESTARTABLE_SERVICES if action == "restart" else POWER_CONTROL_SERVICES
        if service_id not in supported:
            raise OperationError(404, "SERVICE_RESTART_UNSUPPORTED")
        if not self.path.is_file():
            raise OperationError(503, "RESTART_RUNNER_UNAVAILABLE")
        with self._connection(initialize=True) as connection:
            enabled, generation = control_state(self.settings)
            if not enabled:
                raise OperationError(409, "MONITORING_DISABLED")
            now = time()
            runner = self._runner(connection, now)
            if not runner or (action != "restart" and not runner["power_control"]):
                raise OperationError(503, "RESTART_RUNNER_UNAVAILABLE")
            if service_id not in runner["service_ids"].split(","):
                raise OperationError(404, "SERVICE_RESTART_UNSUPPORTED")
            self._expire(connection, now, generation)
            if connection.execute("SELECT 1 FROM restarts WHERE status IN ('QUEUED', 'RUNNING')").fetchone():
                raise OperationError(409, "RESTART_REQUEST_IN_PROGRESS")
            if action == "restart" and connection.execute(
                "SELECT 1 FROM restarts WHERE service_id = ? AND action = 'restart' AND started_at > ?",
                (service_id, now - COOLDOWN_SECONDS),
            ).fetchone():
                raise OperationError(409, "RESTART_COOLDOWN")
            request_id = str(uuid4())
            connection.execute("""
                INSERT INTO restarts (id, service_id, status, requested_at, generation, runner_id, action)
                VALUES (?, ?, 'QUEUED', ?, ?, ?, ?)
            """, (request_id, service_id, now, generation, runner["id"], action))
            return _job(connection.execute("SELECT * FROM restarts WHERE id = ?", (request_id,)).fetchone())

    def status(self, request_id):
        if not self.path.is_file():
            raise OperationError(404, "RESTART_REQUEST_NOT_FOUND")
        with self._connection() as connection:
            _, generation = control_state(self.settings)
            self._expire(connection, time(), generation)
            row = connection.execute("SELECT * FROM restarts WHERE id = ?", (request_id,)).fetchone()
            if row is None:
                raise OperationError(404, "RESTART_REQUEST_NOT_FOUND")
            return _job(row)

    def poll(self, runner_id, service_ids, power_control=False):
        with self._connection(initialize=True) as connection:
            enabled, generation = control_state(self.settings)
            now = time()
            runner = self._runner(connection, now)
            if runner and runner["id"] != runner_id:
                raise OperationError(409, "RESTART_RUNNER_BUSY")
            connection.execute("""
                INSERT INTO runner (singleton, id, service_ids, seen_at, power_control) VALUES (1, ?, ?, ?, ?)
                ON CONFLICT(singleton) DO UPDATE SET id = excluded.id,
                    service_ids = excluded.service_ids, seen_at = excluded.seen_at, power_control = excluded.power_control
            """, (runner_id, ",".join(service_ids), now, power_control))
            self._expire(connection, now, generation)
            connection.execute("""
                UPDATE restarts SET status = 'EXPIRED', finished_at = ?, code = 'RESTART_RUNNER_CHANGED'
                WHERE status = 'QUEUED' AND runner_id <> ?
            """, (now, runner_id))
            connection.execute("DELETE FROM restarts WHERE finished_at <= ?", (now - RETENTION_SECONDS,))
            if not enabled or connection.execute("SELECT 1 FROM restarts WHERE status = 'RUNNING'").fetchone():
                return None
            row = connection.execute("SELECT * FROM restarts WHERE status = 'QUEUED'").fetchone()
            if row is None:
                return None
            if row["service_id"] not in service_ids or (
                row["action"] != "restart" and (not power_control or row["service_id"] not in POWER_CONTROL_SERVICES)
            ):
                connection.execute("""
                    UPDATE restarts SET status = 'EXPIRED', finished_at = ?, code = 'RESTART_SERVICE_DISABLED'
                    WHERE id = ?
                """, (now, row["id"]))
                return None
            connection.execute(
                "UPDATE restarts SET status = 'RUNNING', started_at = ? WHERE id = ?", (now, row["id"]),
            )
            return _job(connection.execute("SELECT * FROM restarts WHERE id = ?", (row["id"],)).fetchone())

    def finish(self, request_id, runner_id, code):
        if not self.path.is_file():
            raise OperationError(409, "RESTART_LEASE_INVALID")
        with self._connection() as connection:
            now = time()
            row = connection.execute("SELECT * FROM restarts WHERE id = ?", (request_id,)).fetchone()
            if row is None or row["runner_id"] != runner_id:
                raise OperationError(409, "RESTART_LEASE_INVALID")
            status = "FAILED" if code else "SUCCEEDED"
            if row["status"] == status and row["code"] == code:
                return _job(row), False
            if row["status"] != "RUNNING" or row["started_at"] <= now - LEASE_SECONDS:
                raise OperationError(409, "RESTART_LEASE_INVALID")
            connection.execute(
                "UPDATE restarts SET status = ?, finished_at = ?, code = ? WHERE id = ?",
                (status, now, code, request_id),
            )
            return _job(connection.execute("SELECT * FROM restarts WHERE id = ?", (request_id,)).fetchone()), True
