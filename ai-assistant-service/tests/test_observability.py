import asyncio
from datetime import datetime, timedelta, timezone

import httpx
import pytest

from app.core.config import Settings
from app.services.observability.clients import Reading, Sources
from app.services.observability.service import MEMORY, _latency_percentiles, services
from app.services.observability.signals import (
    availability,
    csv_value,
    log_expression,
    ssl_hostname,
)


def test_availability_uses_probe_samples_and_reports_coverage():
    end = datetime(2026, 12, 4, 8, tzinfo=timezone.utc)
    start = end - timedelta(minutes=2)
    first = (start + timedelta(seconds=30)).timestamp()
    second = first + 30
    summary = availability({first: 1, second: 1 / 3}, {first: 1, second: 3}, start, end, 30, 10)
    assert summary["coverage"] == 1 / 3
    assert summary["uptimePct"] == 50
    assert summary["series"][-1]["uptimePct"] is None


def test_missing_essential_target_cannot_contribute_to_uptime():
    end = datetime(2026, 12, 4, 8, tzinfo=timezone.utc)
    start = end - timedelta(seconds=30)
    summary = availability({}, {end.timestamp(): 2}, start, end, 30, 15)
    assert summary["coverage"] == 0
    assert summary["uptimePct"] is None


def test_monitoring_memory_selector_and_shared_latency_histogram():
    assert MEMORY.count('service!=""') == 2
    series = [{"metric": {"le": bound}, "values": [[1, value], [2, "0"]]}
              for bound, value in [(".1", "8"), (".2", "95"), ("+Inf", "100")]]
    result = dict(_latency_percentiles(Reading({"data": {"result": series}}, "prometheus", "CONNECTED")))
    assert result == {1: {"p50LatencyMs": pytest.approx(148.27586), "p95LatencyMs": 200, "p99LatencyMs": 200}}


def test_log_filters_escape_literal_input_and_csv_formula():
    assert log_expression("api-gateway", "ERROR", 'a" } |~ ".+"', "", "", None) == (
        '{service="api-gateway",level="ERROR"} |= "a\\" } |~ \\".+\\""'
    )
    assert csv_value("  =HYPERLINK(1)") == "'  =HYPERLINK(1)"
    assert csv_value("actual event") == "actual event"


def test_ssl_accepts_only_exact_names_from_configuration():
    assert ssl_hostname("EXAMPLE.ORG.", ["example.org"]) == "example.org"
    for domain in ("example.org:443", "https://example.org", "127.0.0.1", "example.org@other.org"):
        with pytest.raises(ValueError):
            ssl_hostname(domain, ["example.org", "127.0.0.1"])


def test_duplicate_metric_reads_share_one_request_and_keep_last_known_sample():
    calls = 0

    async def fake_server(request):
        nonlocal calls
        calls += 1
        await asyncio.sleep(0.01)
        if calls > 1:
            return httpx.Response(503)
        return httpx.Response(200, json={"status": "success", "data": {"result": []}})

    async def check():
        sources = Sources(Settings(prometheus_url="http://prometheus", monitoring_cache_ttl=1),
                          httpx.MockTransport(fake_server))
        try:
            first, second = await asyncio.gather(sources.prom("up"), sources.prom("up"))
            assert calls == 1
            assert first == second
            key, (then, sample) = next(iter(sources.cache.items()))
            sources.cache[key] = (then - 2, sample)
            stale = await sources.prom("up")
            assert stale.status == "STALE_DATA"
            assert stale.last_successful_at == first.last_successful_at
        finally:
            await sources.close()

    asyncio.run(check())


def test_registry_and_metrics_do_not_imply_endpoint_health():
    async def fake_server(request):
        if request.url.host == "registry":
            return httpx.Response(200, json={"applications": {"application": [
                {"name": "AI-ASSISTANT-SERVICE", "instance": [{"status": "UP", "hostName": "ai"}]},
            ]}})
        return httpx.Response(503)

    async def check():
        sources = Sources(Settings(eureka_server="http://registry/eureka", prometheus_url="http://prometheus"),
                          httpx.MockTransport(fake_server))
        try:
            result = await services(sources)
            entry = next(row for row in result["data"] if row["id"] == "ai-assistant-service")
            assert result["status"] == "PARTIAL_DATA"
            assert entry["eurekaStatus"] == "REGISTERED"
            assert entry["scrapeStatus"] == "UNKNOWN"
            assert entry["status"] == "UNKNOWN"
            assert entry["cpuPct"] is None
        finally:
            await sources.close()

    asyncio.run(check())


def test_monitoring_scoped_roles_require_a_separate_export_permission(monkeypatch):
    from fastapi.testclient import TestClient

    from app.core.config import settings
    from app.core.security import require_admin
    from main import app

    monkeypatch.setattr(settings, "monitoring_scoped_roles_enabled", True)
    roles = ["ROLE_ADMIN", "MONITORING_READ", "MONITORING_LOG_READ"]
    monkeypatch.setitem(app.dependency_overrides, require_admin, lambda: {"roles": roles})
    client = TestClient(app, raise_server_exceptions=False)
    forbidden = client.get("/api/admin/monitoring/logs/export")
    assert forbidden.status_code == 403
    assert "MONITORING_PERMISSION_REQUIRED" in forbidden.text
    roles.append("MONITORING_LOG_EXPORT")
    allowed = client.get("/api/admin/monitoring/logs/export?limit=0")
    assert allowed.status_code == 422
