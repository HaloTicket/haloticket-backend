from subprocess import CompletedProcess, TimeoutExpired
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock
from uuid import uuid4

from fastapi import FastAPI
from fastapi.testclient import TestClient

from app.api.endpoints import monitoring_operations
from app.core.config import settings
from app.core.security import require_admin, require_login


def setup_api(tmp_path, monkeypatch, *, token=None):
    monkeypatch.setattr(settings, "monitoring_demo_db_path", str(tmp_path / "demo.sqlite3"))
    monkeypatch.setattr(settings, "monitoring_enabled", True)
    monkeypatch.setattr(settings, "monitoring_scoped_roles_enabled", True)
    monkeypatch.delenv("MONITORING_CONTROL_PATH", raising=False)
    if token:
        monkeypatch.setenv("MONITORING_RUNNER_TOKEN", token)
    else:
        monkeypatch.delenv("MONITORING_RUNNER_TOKEN", raising=False)
    app = FastAPI()
    app.include_router(monitoring_operations.router, prefix="/api/admin")
    app.include_router(monitoring_operations.runner_router)
    return app, TestClient(app)


ADMIN = "/api/admin/monitoring"
RUNNER = "/api/internal/monitoring-runner"
RESTART = ADMIN + "/services/event-service/restart"
TOKEN = "oW6gkFrtWT7nSrganzvpSyXvnZ4U6o7DafHyWVajv2U"
OPERATOR = ["ADMIN", "MONITORING_READ", "MONITORING_OPERATE"]
CONFIRMED = {"confirmed": True}


def test_control_persists_and_respects_deployment_lock(tmp_path, monkeypatch):
    app, client = setup_api(tmp_path, monkeypatch)
    cache = SimpleNamespace(invalidate=AsyncMock())
    app.state.monitoring_sources = SimpleNamespace(clear_cache=Mock(), aggregate=cache)
    roles = ["ADMIN", "MONITORING_READ"]
    app.dependency_overrides[require_login] = lambda: {"roles": ["USER"]}
    assert client.get(ADMIN + "/control").status_code == 403
    app.dependency_overrides[require_admin] = lambda: {"roles": roles, "sub": "admin-1"}
    assert client.get(ADMIN + "/control").json() == {
        "enabled": True, "canChange": False,
        "restart": {"available": False, "serviceIds": [], "supportedServiceIds": []},
        "power": {"serviceIds": [], "supportedServiceIds": []},
    }
    assert client.put(ADMIN + "/control", json={"enabled": False}).status_code == 403
    roles.append("MONITORING_OPERATE")
    assert client.put(ADMIN + "/control", json={"enabled": "false"}).status_code == 422
    assert client.put(ADMIN + "/control", json={"enabled": False}).json()["enabled"] is False
    cache.invalidate.assert_awaited_once_with("all")
    app.state.monitoring_sources.clear_cache.assert_called_once_with()
    assert client.get(ADMIN + "/control").json()["enabled"] is False
    assert (tmp_path / "monitoring-control.json").exists()
    assert not (tmp_path / "demo.sqlite3").exists()
    assert client.put(ADMIN + "/control", json={"enabled": True}).json()["enabled"] is True
    monkeypatch.setattr(settings, "monitoring_enabled", False)
    control = client.get(ADMIN + "/control").json()
    assert control["enabled"] is False and control["canChange"] is False
    assert client.put(ADMIN + "/control", json={"enabled": True}).status_code == 409


def test_restart_requires_online_runner_and_one_confirmation(tmp_path, monkeypatch):
    app, client = setup_api(tmp_path, monkeypatch, token=TOKEN)
    cache = SimpleNamespace(invalidate=AsyncMock())
    app.state.monitoring_sources = SimpleNamespace(clear_cache=Mock(), aggregate=cache)
    app.dependency_overrides[require_admin] = lambda: {"roles": OPERATOR, "sub": "admin-1"}
    runner_id = str(uuid4())
    runner = {"runnerId": runner_id, "serviceIds": ["event-service"]}
    headers = {"Authorization": f"Bearer {TOKEN}"}
    assert client.post(RUNNER + "/poll", json=runner).status_code == 404
    assert client.post(RESTART, json=CONFIRMED).status_code == 503
    assert client.post(RUNNER + "/poll", headers=headers, json=runner).json()["restartRequest"] is None
    assert client.get(ADMIN + "/control").json()["restart"]["serviceIds"] == ["event-service"]
    assert client.post(RESTART, json={"confirmed": False}).status_code == 422
    assert client.post(RESTART + "?demoScenario=healthy", json=CONFIRMED).status_code == 409
    assert client.post(ADMIN + "/services/redis/restart", json=CONFIRMED).status_code == 404
    response = client.post(RESTART, json=CONFIRMED)
    assert response.status_code == 202
    job = response.json()
    assert job["status"] == "QUEUED"
    assert client.post(RESTART, json=CONFIRMED).status_code == 409
    running = client.post(RUNNER + "/poll", headers=headers, json=runner).json()["restartRequest"]
    assert running["id"] == job["id"] and running["status"] == "RUNNING"
    result = f"/restart-requests/{job['id']}"
    body = {"runnerId": str(uuid4()), "code": None}
    assert client.post(RUNNER + result + "/result", headers=headers, json=body).status_code == 409
    body["runnerId"] = runner_id
    assert client.post(RUNNER + result + "/result", headers=headers, json=body).status_code == 200
    cache.invalidate.assert_awaited_once_with("services", "overview", "observability")
    app.state.monitoring_sources.clear_cache.assert_called_once_with()
    assert client.get(ADMIN + result).json()["status"] == "SUCCEEDED"
    assert client.post(RESTART, json=CONFIRMED).status_code == 409


def test_restart_expires_when_disabled_or_when_runner_goes_offline(tmp_path, monkeypatch):
    app, client = setup_api(tmp_path, monkeypatch, token=TOKEN)
    app.dependency_overrides[require_admin] = lambda: {"roles": OPERATOR, "sub": "admin-1"}
    assert client.put(ADMIN + "/control", json={"enabled": True}).status_code == 200
    from app.services.observability import operations

    clock = [1_800_000_000]
    monkeypatch.setattr(operations, "time", lambda: clock[0])
    runner = {"runnerId": str(uuid4()), "serviceIds": ["event-service"]}
    headers = {"Authorization": f"Bearer {TOKEN}"}

    def poll():
        return client.post(RUNNER + "/poll", headers=headers, json=runner).json()["restartRequest"]

    assert poll() is None
    queued = client.post(RESTART, json=CONFIRMED).json()
    assert client.put(ADMIN + "/control", json={"enabled": False}).status_code == 200
    assert client.put(ADMIN + "/control", json={"enabled": True}).status_code == 200
    assert poll() is None
    status_path = ADMIN + "/restart-requests/"
    assert client.get(status_path + queued["id"]).json()["status"] == "EXPIRED"
    stale = client.post(RESTART, json=CONFIRMED).json()
    clock[0] += 300
    assert client.get(ADMIN + "/control").json()["restart"]["available"] is False
    assert poll() is None
    assert client.get(status_path + stale["id"]).json()["status"] == "EXPIRED"


def test_stop_and_start_require_a_capable_runner_keep_the_service_and_allow_recovery(tmp_path, monkeypatch):
    app, client = setup_api(tmp_path, monkeypatch, token=TOKEN)
    app.dependency_overrides[require_admin] = lambda: {"roles": OPERATOR, "sub": "admin-1"}
    runner_id = str(uuid4())
    runner = {"runnerId": runner_id, "serviceIds": ["loki", "api-gateway"]}
    headers = {"Authorization": f"Bearer {TOKEN}"}
    poll = lambda: client.post(RUNNER + "/poll", headers=headers, json=runner).json()["restartRequest"]

    assert poll() is None
    assert client.post(ADMIN + "/services/loki/stop", json=CONFIRMED).status_code == 503
    runner["powerControl"] = True
    assert poll() is None
    assert client.get(ADMIN + "/control").json()["power"]["serviceIds"] == ["loki"]
    assert client.post(ADMIN + "/services/api-gateway/stop", json=CONFIRMED).status_code == 404
    assert client.post(ADMIN + "/services/loki/stop", json={"confirmed": False}).status_code == 422
    assert client.post(ADMIN + "/services/loki/start?demoScenario=healthy", json=CONFIRMED).status_code == 409

    for action in ("stop", "start"):
        reply = client.post(ADMIN + f"/services/loki/{action}", json=CONFIRMED)
        assert reply.status_code == 202
        job = reply.json()
        assert job["action"] == action
        assert poll()["action"] == action
        result = f"/restart-requests/{job['id']}/result"
        assert client.post(RUNNER + result, headers=headers, json={"runnerId": runner_id, "code": None}).status_code == 200


def test_runner_start_and_stop_use_only_the_selected_existing_container(monkeypatch, tmp_path):
    from app.services.observability import restart_runner

    calls = []
    container_id = "a" * 64

    def docker(args, **options):
        calls.append(args)
        return CompletedProcess(args, 0, stdout=container_id + "\n")

    monkeypatch.setattr(restart_runner.subprocess, "run", docker)
    compose = restart_runner.Compose(("docker", "compose"), tmp_path, {"loki", "api-gateway"})
    assert compose.operate("stop", "api-gateway") == "RESTART_CONTAINER_NOT_FOUND"
    assert compose.operate("stop", "loki") is None
    assert compose.operate("start", "loki") is None
    assert calls == [
        ["docker", "compose", "ps", "--all", "--quiet", "loki"],
        ["docker", "container", "stop", "--time", "10", container_id],
        ["docker", "compose", "ps", "--all", "--quiet", "loki"],
        ["docker", "container", "start", container_id],
    ]


def test_runner_uses_only_fixed_compose_commands(monkeypatch, tmp_path):
    from app.services.observability import restart_runner

    calls = []

    def docker(args, **options):
        calls.append(args)
        assert options["cwd"] == tmp_path
        return CompletedProcess(args, 0, stdout="container-id\n")

    monkeypatch.setattr(restart_runner.subprocess, "run", docker)
    compose = restart_runner.Compose(("docker", "compose"), tmp_path, {"loki"})
    assert compose.restart("redis") == "RESTART_CONTAINER_NOT_FOUND"
    assert not calls
    assert compose.restart("loki") is None
    assert calls == [
        ["docker", "compose", "ps", "--all", "--quiet", "loki"],
        ["docker", "compose", "restart", "--no-deps", "--timeout", "10", "loki"],
    ]

    def timed_out(args, **options):
        raise TimeoutExpired(args, options["timeout"])

    monkeypatch.setattr(restart_runner.subprocess, "run", timed_out)
    assert compose.restart("loki") == "RESTART_COMMAND_TIMEOUT"
