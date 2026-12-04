from datetime import datetime, timedelta

from fastapi.testclient import TestClient

from app.core.config import Settings, settings
from app.core.security import get_verifier, require_admin
from app.services.observability.demo import DemoStore, setup
from main import app


def test_demo_storage_is_off_by_default_and_fails_closed_in_production(tmp_path):
    file = tmp_path / "demo.sqlite3"
    assert setup(Settings(_env_file=None, monitoring_demo_db_path=str(file))) is None
    assert setup(Settings(_env_file=None, monitoring_demo_enabled=True, monitoring_demo_db_path=str(file))) is None
    assert not file.exists()


def test_demo_routes_use_persisted_history_and_isolated_mutations(tmp_path, monkeypatch):
    path = tmp_path / "demo.sqlite3"
    store = DemoStore(path, 42)
    monkeypatch.setattr(app.state, "monitoring_demo", store, raising=False)
    monkeypatch.setattr(settings, "monitoring_scoped_roles_enabled", True)
    roles = ["ROLE_ADMIN", "MONITORING_READ", "MONITORING_LOG_READ"]
    client = TestClient(app)
    base = "/api/admin/monitoring"
    params = {"demoScenario": "degraded"}
    monkeypatch.setitem(app.dependency_overrides, get_verifier, object)
    assert client.get(base + "/overview", params=params).status_code in (401, 403)
    monkeypatch.setitem(app.dependency_overrides, require_admin, lambda: {"roles": roles})

    def read(path, **query):
        reply = client.get(base + "/" + path, params={**params, **query})
        assert reply.status_code == 200, reply.text
        assert reply.json()["source"] == "demo-db"
        return reply.json()["data"]

    assert client.get(base + "/demo-availability").json()["enabled"]
    overview = read("overview")
    assert len(read("services")) == overview["servicesTotal"]
    statuses = ("servicesUp", "servicesDown", "servicesDegraded", "servicesUnknown")
    assert sum(overview[key] for key in statuses) == overview["servicesTotal"]
    for period in ("24h", "7d", "30d"):
        result = read("uptime", range=period)
        assert 2 <= len(result["series"]) <= 480
        assert result["coverage"] == 1
    series = result["series"]
    timestamps = [datetime.fromisoformat(series[index]["timestamp"]) for index in (0, -1)]
    assert timestamps[1] - timestamps[0] > timedelta(days=29)
    assert overview["uptimePct"] < 100
    performance = read("performance", range="30d")
    assert len(performance["endpoints"]) >= 12
    assert 0 <= performance["p50LatencyMs"] <= performance["p95LatencyMs"] <= performance["p99LatencyMs"]
    assert read("logs/statistics")["total"] == 386
    first = read("logs", limit=10)
    second = read("logs", limit=10, cursor=first["nextCursor"])
    assert not {row["id"] for row in first["entries"]}.intersection(row["id"] for row in second["entries"])
    assert read("logs", source="audit")["entries"][0]["level"] == "AUDIT"
    assert client.get(base + "/logs/export", params=params).status_code == 403
    assert len(read("ssl")) == 2 and len(read("ssl/history")) >= 10
    assert client.post(base + "/ssl/check", params=params, json={"domain": "blocked.example.test"}).status_code == 422
    assert client.post(base + "/alert-channels/test", params=params, json={"channelId": "email"}).status_code == 403
    roles.append("MONITORING_SEND_TEST")
    before = len(read("alert-deliveries"))
    reply = client.post(base + "/alert-channels/test", params=params, json={"channelId": "email"})
    assert reply.status_code == 200 and reply.json()["data"]["message"] == "Gửi thử mô phỏng"
    reopened = DemoStore(path, 42)
    assert len(reopened.session("degraded").data["deliveries"]) == before + 1
    assert len(reopened.session("healthy").data["deliveries"]) == before
    assert len(read("alert-rules")) == 12
    assert len(read("alerts")) == overview["alertsOpen"]
