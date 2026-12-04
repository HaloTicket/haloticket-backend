"""Thu thập chỉ số ứng dụng với tập nhãn giới hạn và che dữ liệu nhạy cảm trong nhật ký yêu cầu."""

import json
import logging
import os
import re
from datetime import datetime, timezone
from logging.handlers import RotatingFileHandler
from time import monotonic
from uuid import uuid4

from prometheus_client import Counter, Histogram

HTTP_DURATION = Histogram(
    "http_server_requests_seconds", "HTTP request execution time", ("method", "uri", "status"),
    buckets=(0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 0.75, 1, 2, 5, 10, 30, 60),
)
AI_DURATION = Histogram("haloticket_ai_call_seconds", "Model call duration", ("provider", "outcome"))
AI_TOKENS = Counter("haloticket_ai_tokens_total", "Model token usage", ("provider", "direction"))
WORK_DURATION = Histogram("haloticket_ai_work_seconds", "AI service operation duration", ("operation",))
_TRACE_ID = re.compile(r"[a-zA-Z0-9_-]{8,64}\Z")
_REQUEST_LOG = logging.getLogger("haloticket.request")


def configure_request_log():
    path = os.getenv("MONITORING_LOG_FILE")
    if not path or _REQUEST_LOG.handlers:
        return
    try:
        handler = RotatingFileHandler(path, maxBytes=5 << 20, backupCount=2, encoding="utf-8")
    except OSError as exc:
        logging.getLogger(__name__).warning("Monitoring log file unavailable (%s)", type(exc).__name__)
        return
    _REQUEST_LOG.setLevel(logging.INFO)
    _REQUEST_LOG.addHandler(handler)
    _REQUEST_LOG.propagate = False


def record_ai_call(provider, ok, error_code, latency_ms, input_tokens, output_tokens):
    provider = provider if provider in {"gemini", "groq", "openai"} else "other"
    outcome = "ok" if ok else "timeout" if error_code and "TIMEOUT" in error_code else "error"
    AI_DURATION.labels(provider, outcome).observe(max(0, latency_ms) / 1000)
    for direction, tokens in (("input", input_tokens), ("output", output_tokens)):
        if tokens is not None and tokens >= 0:
            AI_TOKENS.labels(provider, direction).inc(tokens)


def record_admin_action(action, subject, resource):
    logger = _REQUEST_LOG if _REQUEST_LOG.handlers else logging.getLogger(__name__)
    logger.info(json.dumps({
        "timestamp": datetime.now(timezone.utc).isoformat(),
        "service": "ai-assistant-service", "level": "AUDIT",
        "message": action, "operator": str(subject or "")[:128], "resource": resource,
    }))


class ObserveRequests:
    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http" or scope.get("path") in {"/metrics", "/health"}:
            return await self.app(scope, receive, send)
        headers = dict(scope.get("headers", ()))
        correlation = headers.get(b"x-correlation-id", b"").decode("ascii", errors="ignore")
        correlation = correlation if _TRACE_ID.fullmatch(correlation) else uuid4().hex
        request_id = headers.get(b"x-request-id", b"").decode("ascii", errors="ignore")
        request_id = request_id if _TRACE_ID.fullmatch(request_id) else uuid4().hex
        started = monotonic()
        status = 500

        async def collect(message):
            nonlocal status
            if message["type"] == "http.response.start":
                status = message["status"]
                message["headers"] = [
                    *((name, value) for name, value in message.get("headers", ()) if name != b"x-correlation-id"),
                    (b"x-correlation-id", correlation.encode()),
                ]
            await send(message)

        try:
            await self.app(scope, receive, collect)
        finally:
            duration = monotonic() - started
            endpoint = getattr(scope.get("route"), "path_format", "NOT_FOUND")
            method = scope.get("method", "OTHER")
            if method not in {"GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "TRACE", "CONNECT"}:
                method = "OTHER"
            HTTP_DURATION.labels(method, endpoint, str(status)).observe(duration)
            if _REQUEST_LOG.handlers:
                _REQUEST_LOG.info(json.dumps({
                    "timestamp": datetime.now(timezone.utc).isoformat(), "service": "ai-assistant-service",
                    "level": "ERROR" if status >= 500 else "WARN" if status >= 400 else "INFO",
                    "message": "HTTP request completed", "correlationId": correlation,
                    "requestId": request_id,
                    "httpMethod": method, "endpoint": endpoint, "statusCode": status,
                    "durationMs": round(duration * 1000, 2),
                }))
