"""Đọc nhật ký Loki và nhật ký kiểm toán theo quyền truy cập và giới hạn truy vấn."""

import hashlib
import json
from datetime import datetime, timedelta, timezone
from zoneinfo import ZoneInfo

from .cache import remember
from .clients import Reading, number, now, prom_rows, response
from .service import INVENTORY, RANGES
from .signals import log_expression, utc_timestamp

NANOSECONDS = 1_000_000_000
AUDIT_ZONE = ZoneInfo("Asia/Ho_Chi_Minh")


def bounds(period, start, end):
    end = end or datetime.now(timezone.utc)
    start = start or end - timedelta(seconds=900 if period == "15m" else RANGES[period][0])
    if not start.tzinfo or not end.tzinfo or not timedelta(0) < end - start <= timedelta(days=30):
        raise ValueError("Log range must be between zero and 30 days, with a timezone")
    return int(start.timestamp() * NANOSECONDS), int(end.timestamp() * NANOSECONDS)


def _safe_field(value, mask):
    return mask(str(value)[:2048]) if value is not None else None


def _entry(stream, stamp, line, mask):
    try:
        fields = json.loads(line)
    except ValueError:
        fields = {}
    if not isinstance(fields, dict):
        fields = {}
    message = fields.get("message", line)
    identity = hashlib.sha256(f'{stream.get("service")}:{stamp}:{line}'.encode()).hexdigest()[:24]
    entry = {
        "id": identity,
        "timestamp": utc_timestamp(int(stamp) / NANOSECONDS),
        "service": _safe_field(stream.get("service"), mask),
        "source": "loki",
        "level": stream.get("level"),
        "message": _safe_field(message, mask),
        "correlationId": _safe_field(fields.get("correlationId"), mask),
        "requestId": _safe_field(fields.get("requestId"), mask),
        "endpoint": _safe_field(fields.get("endpoint"), mask),
        "method": _safe_field(fields.get("httpMethod"), mask),
        "httpStatus": fields.get("statusCode") if isinstance(fields.get("statusCode"), int) else None,
        "logger": _safe_field(fields.get("logger"), mask),
        "operator": None,
        "ipAddress": None,
    }
    # Chỉ giữ các trường đã chọn và đã che trước khi trả chi tiết hoặc ghi cache.
    entry["raw"] = json.dumps({key: entry[key] for key in (
        "level", "service", "message", "correlationId", "requestId", "endpoint", "httpStatus",
    ) if entry[key] is not None}, ensure_ascii=False) if fields else entry["message"]
    return entry


def _expression(filters):
    expression = log_expression(filters.service, filters.level, filters.query, filters.correlation,
                                filters.request_id, filters.http_status)
    if filters.source in {"application", "infrastructure"}:
        names = [name for name, (kind, _, _) in INVENTORY.items()
                 if kind not in {"service", "discovery", "gateway"}]
        operator = "=~" if filters.source == "infrastructure" else "!~"
        expression = "{" + f"service{operator}" + json.dumps("|".join(names)) + "," + expression[1:]
    return expression


async def search(sources, filters, authorization=None, *, scope=None):
    load = lambda: _search(sources, filters, authorization)
    if not scope or filters.source == "audit":
        return await load()
    return await remember(sources, "logs", vars(filters), load, scope=scope)


async def _search(sources, filters, authorization=None):
    # Dùng cùng bộ che dữ liệu với API cũ cho cả chi tiết nhật ký và tệp CSV.
    from app.api.endpoints.admin import mask_sensitive

    start, end = bounds(filters.period, filters.start, filters.end)
    if filters.cursor is not None:
        end = min(end, filters.cursor)
    if end <= start:
        reading = Reading(None, "loki", "CONNECTED", now(), now())
        return response({"entries": [], "nextCursor": None}, (reading,), status="NO_DATA")
    if filters.source == "audit":
        return await audit(sources, filters, start, end, authorization, mask_sensitive)
    expression = _expression(filters)
    reading = await sources.read("loki", "/loki/api/v1/query_range", cache=False, params={
        "query": expression, "start": start, "end": end, "limit": filters.limit, "direction": "backward",
    })
    if reading.data is None:
        return response(None, (reading,))
    rows = []
    for group in prom_rows(reading):
        stream = group.get("stream", {})
        for stamp, line in group.get("values", []):
            rows.append((int(stamp), _entry(stream, stamp, line, mask_sensitive)))
    rows.sort(key=lambda row: (row[0], row[1]["id"]), reverse=True)
    rows = rows[:filters.limit]
    return response({
        "entries": [entry for _, entry in rows],
        "nextCursor": str(rows[-1][0] - 1) if len(rows) == filters.limit else None,
    }, (reading,), status="NO_DATA" if not rows else None)


async def audit(sources, filters, start, end, authorization, mask):
    reading, http_status = await sources.forward("gateway", "/api/users/admin/audit",
                                                 params={"page": 1, "size": min(filters.limit, 100)},
                                                 authorization=authorization)
    if http_status >= 400:
        return response(None, (reading,))
    items = []
    if (filters.level not in (None, "", "AUDIT") or filters.service not in (None, "user-service")
            or filters.request_id or filters.correlation or filters.http_status):
        return response({"entries": [], "nextCursor": None}, (reading,), status="NO_DATA")
    for row in (reading.data or {}).get("content", []):
        try:
            timestamp = datetime.fromisoformat(row["createdAt"])
            if timestamp.tzinfo is None:
                timestamp = timestamp.replace(tzinfo=AUDIT_ZONE)
            ns = int(timestamp.timestamp() * NANOSECONDS)
        except (KeyError, TypeError, ValueError):
            continue
        if not start <= ns <= end:
            continue
        message = mask(" ".join(filter(None, (row.get("action"), row.get("reason")))))
        if filters.query and filters.query.casefold() not in message.casefold():
            continue
        items.append({
            "id": str(row["id"]), "timestamp": timestamp.astimezone(timezone.utc).isoformat(), "service": "user-service",
            "level": "AUDIT", "message": message, "source": "audit",
            "operator": _safe_field(row.get("actorEmail"), mask),
        })
    return response({"entries": items[:filters.limit], "nextCursor": None}, (reading,),
                    status="NO_DATA" if not items and reading.status == "CONNECTED" else None)


async def statistics(sources, filters, authorization=None, *, scope=None):
    load = lambda: _statistics(sources, filters, authorization)
    if not scope or filters.source == "audit":
        return await load()
    return await remember(sources, "log_stats", vars(filters), load, group="logs", scope=scope)


async def _statistics(sources, filters, authorization):
    if filters.source == "audit":
        result = await search(sources, filters, authorization)
        if result["data"] is not None:
            total = len(result["data"]["entries"])
            result["data"] = {"total": total, "levels": {"AUDIT": total}, "isSampled": True}
        return result
    start, end = bounds(filters.period, filters.start, filters.end)
    selector = _expression(filters)
    seconds = max(1, (end - start) // NANOSECONDS)
    reading = await sources.read("loki", "/loki/api/v1/query", cache=False, params={
        "query": f"sum by (level) (count_over_time({selector} [{seconds}s]))", "time": end,
    })
    levels = {}
    for row in prom_rows(reading):
        value = number(row["value"][1])
        if value is not None:
            levels[row.get("metric", {}).get("level") or "UNKNOWN"] = int(value)
    data = {"levels": levels, "total": sum(levels.values())} if reading.data is not None else None
    return response(data, (reading,))
