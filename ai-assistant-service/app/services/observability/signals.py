"""Kiểm tra và tổng hợp các tín hiệu thu thập từ nguồn giám sát."""

import ipaddress
import json
import re
from datetime import datetime, timedelta, timezone

_HOST = re.compile(r"(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?")
_LABEL = re.compile(r"[a-z0-9][a-z0-9-]{0,79}")


def utc_timestamp(timestamp):
    return datetime.fromtimestamp(float(timestamp), tz=timezone.utc).isoformat()


def availability(ratios, counts, start, end, step, cadence):
    """Tính tỷ lệ hoạt động theo số mẫu thực đo và báo độ phủ của các mẫu."""
    buckets = round((end - start).total_seconds() / step)
    expected_per_bucket = max(1, step // cadence)
    series = []
    measured = 0
    successful = 0.0
    for index in range(1, buckets + 1):
        time = start + timedelta(seconds=step * index)
        stamp = time.timestamp()
        ratio = ratios.get(stamp)
        count = min(expected_per_bucket, counts.get(stamp) or 0)
        valid = ratio is not None and 0 <= ratio <= 1 and count > 0
        if valid:
            measured += count
            successful += ratio * count
        series.append({
            "timestamp": time.isoformat(),
            "uptimePct": ratio * 100 if valid else None,
            "latencyMs": None,
        })
    return {
        "coverage": measured / (buckets * expected_per_bucket) if buckets else 0.0,
        "uptimePct": successful / measured * 100 if measured else None,
        "series": series,
    }


def service_id(value):
    if not _LABEL.fullmatch(value):
        raise ValueError("Invalid service identifier")
    return value


def ssl_hostname(value, allowlist):
    value = value.strip().lower().removesuffix(".")
    if not _HOST.fullmatch(value) or value not in allowlist:
        raise ValueError("Domain not allowed")
    return value


def public_address(value):
    address = ipaddress.ip_address(value)
    if address.version == 6 and address.ipv4_mapped:
        address = address.ipv4_mapped
    if not address.is_global or address.is_multicast:
        raise ValueError("Domain must resolve to a public address")
    return address


def log_expression(service, level, query, correlation, request, http_status):
    """Dựng bộ chọn nhãn và bộ lọc theo giá trị nguyên văn từ đầu vào đã định kiểu."""
    selector = 'service=~".+"' if not service else "service=" + json.dumps(service_id(service))
    if level:
        if level not in {"DEBUG", "INFO", "WARN", "ERROR", "TRACE", "AUDIT"}:
            raise ValueError("Invalid log level")
        selector += ",level=" + json.dumps(level)
    expression = "{" + selector + "}"
    for value in (query, correlation, request):
        if value:
            expression += " |= " + json.dumps(value, ensure_ascii=False)
    if correlation or request or http_status is not None:
        expression += " | json"
        if correlation:
            expression += " | correlationId=" + json.dumps(correlation, ensure_ascii=False)
        if request:
            expression += " | requestId=" + json.dumps(request, ensure_ascii=False)
        if http_status is not None:
            expression += f" | statusCode={int(http_status)}"
    return expression


def csv_value(value):
    if value is None:
        return ""
    value = str(value)
    if value.lstrip().startswith(("=", "+", "-", "@")) or value.startswith(("\t", "\r", "\n")):
        return "'" + value
    return value
