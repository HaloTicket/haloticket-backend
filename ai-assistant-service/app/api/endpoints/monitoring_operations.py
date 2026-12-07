"""API điều khiển giám sát và giao việc cho runner trên máy chủ."""

import asyncio
import sqlite3
from secrets import compare_digest
from typing import Annotated, Literal

from fastapi import APIRouter, Depends, Header, HTTPException, Path, Request, Response
from pydantic import BaseModel, ConfigDict, Field, StrictBool, UUID4

from app.core.config import settings
from app.core.security import require_admin, roles_of
from app.services.observability import operations
from app.services.observability.instrumentation import record_admin_action

router = APIRouter(prefix="/monitoring")
runner_router = APIRouter(prefix=operations.RUNNER_API_PREFIX, include_in_schema=False)

Admin = Annotated[dict, Depends(require_admin)]
Service = Annotated[str, Path(pattern=r"^[a-z0-9][a-z0-9-]{0,79}$")]
_control_lock = asyncio.Lock()


def _has_scope(claims, scope):
    return not settings.monitoring_scoped_roles_enabled or bool(
        roles_of(claims) & {f"MONITORING_{scope}", f"ROLE_MONITORING_{scope}"}
    )


def _check_scopes(claims, *scopes):
    if not all(_has_scope(claims, scope) for scope in scopes):
        raise HTTPException(403, detail={"code": "MONITORING_PERMISSION_REQUIRED"})


def _require_runner(authorization: Annotated[str, Header()] = ""):
    token = operations.restart_runner_token()
    if token is None or not compare_digest(authorization.encode(), f"Bearer {token}".encode()):
        raise HTTPException(404)


def _execute(action, *args):
    try:
        return action(*args)
    except operations.OperationError as exc:
        raise HTTPException(exc.status, detail={"code": exc.code}) from exc
    except (OSError, sqlite3.Error) as exc:
        raise HTTPException(503, detail={"code": "MONITORING_CONTROL_UNAVAILABLE"}) from exc


def _control(claims):
    enabled = operations.monitoring_enabled(settings)
    can_operate = _has_scope(claims, "OPERATE")
    service_ids = []
    power_ids = []
    if enabled and can_operate and operations.restart_runner_token():
        try:
            queue = operations.RestartQueue(settings)
            service_ids = queue.capabilities()
            power_ids = queue.capabilities(power=True)
        except (OSError, sqlite3.Error):
            # Lỗi hàng đợi không được khóa thao tác bật/tắt giám sát.
            pass
    paused_at = operations.monitoring_paused_at(settings) if not enabled else None
    return {
        "enabled": enabled, "canChange": settings.monitoring_enabled and can_operate,
        **({"pausedAt": paused_at.isoformat()} if paused_at else {}),
        "restart": {
            "available": bool(service_ids), "serviceIds": service_ids,
            "supportedServiceIds": sorted(operations.RESTARTABLE_SERVICES) if enabled and can_operate else [],
        },
        "power": {
            "serviceIds": power_ids,
            "supportedServiceIds": sorted(operations.POWER_CONTROL_SERVICES) if enabled and can_operate else [],
        },
    }


async def _invalidate_cache(request, *groups):
    sources = getattr(request.app.state, "monitoring_sources", None)
    if sources is not None:
        sources.clear_cache()
        await sources.aggregate.invalidate(*groups)


class ToggleMonitoring(BaseModel):
    model_config = ConfigDict(extra="forbid")
    enabled: StrictBool


class ConfirmRestart(BaseModel):
    model_config = ConfigDict(extra="forbid")
    confirmed: StrictBool


class RunnerPoll(BaseModel):
    model_config = ConfigDict(extra="forbid")
    runnerId: UUID4
    serviceIds: list[Annotated[str, Field(max_length=80)]] = Field(
        min_length=1, max_length=len(operations.RESTARTABLE_SERVICES),
    )
    powerControl: StrictBool = False


class RunnerResult(BaseModel):
    model_config = ConfigDict(extra="forbid")
    runnerId: UUID4
    code: Literal[
        "RESTART_CONTAINER_NOT_FOUND", "RESTART_COMMAND_FAILED",
        "RESTART_COMMAND_TIMEOUT", "RESTART_RUNNER_COOLDOWN",
    ] | None


@router.get("/control")
def get_control(response: Response, claims: Admin):
    _check_scopes(claims, "READ")
    response.headers["Cache-Control"] = "no-store"
    return _control(claims)


@router.put("/control")
async def put_control(request: Request, data: ToggleMonitoring, claims: Admin):
    _check_scopes(claims, "READ", "OPERATE")
    if "demoScenario" in request.query_params:
        raise HTTPException(409, detail={"code": "MONITORING_CONTROL_DEMO_UNAVAILABLE"})
    async with _control_lock:
        if await asyncio.to_thread(_execute, operations.set_monitoring_enabled, settings, data.enabled):
            action = "MONITORING_ENABLED" if data.enabled else "MONITORING_DISABLED"
            record_admin_action(action, claims.get("sub"), "system-monitoring")
            await _invalidate_cache(request, "all")
    return await asyncio.to_thread(_control, claims)


@router.post("/services/{service_id}/{action}", status_code=202)
def request_service_action(request: Request, service_id: Service, action: Literal["restart", "start", "stop"],
                           data: ConfirmRestart, claims: Admin):
    _check_scopes(claims, "READ", "OPERATE")
    if "demoScenario" in request.query_params:
        raise HTTPException(409, detail={"code": "RESTART_DEMO_UNAVAILABLE"})
    if not data.confirmed:
        raise HTTPException(422, detail={"code": "RESTART_CONFIRMATION_REQUIRED"})
    if not operations.monitoring_enabled(settings):
        raise HTTPException(409, detail={"code": "MONITORING_DISABLED"})
    if not operations.restart_runner_token():
        raise HTTPException(503, detail={"code": "RESTART_RUNNER_UNAVAILABLE"})
    job = _execute(operations.RestartQueue(settings).enqueue, service_id, action)
    record_admin_action(
        f"MONITORING_SERVICE_{action.upper()}_REQUESTED", claims.get("sub"), f"{service_id}:{job['id']}",
    )
    return job


@router.get("/restart-requests/{request_id}")
def get_restart(response: Response, request_id: UUID4, claims: Admin):
    _check_scopes(claims, "READ", "OPERATE")
    response.headers["Cache-Control"] = "no-store"
    return _execute(operations.RestartQueue(settings).status, str(request_id))


@runner_router.post("/poll", dependencies=[Depends(_require_runner)])
def poll_restart(data: RunnerPoll):
    service_ids = set(data.serviceIds)
    if not service_ids.issubset(operations.RESTARTABLE_SERVICES):
        raise HTTPException(422, detail={"code": "RESTART_INVALID_RUNNER_SERVICES"})
    job = _execute(
        operations.RestartQueue(settings).poll, str(data.runnerId), sorted(service_ids), data.powerControl,
    )
    return {"restartRequest": job}


@runner_router.post("/restart-requests/{request_id}/result", dependencies=[Depends(_require_runner)])
async def finish_restart(request: Request, request_id: UUID4, data: RunnerResult):
    job, changed = await asyncio.to_thread(
        _execute, operations.RestartQueue(settings).finish, str(request_id), str(data.runnerId), data.code,
    )
    if changed:
        record_admin_action(
            f"MONITORING_SERVICE_{job['action'].upper()}_{job['status']}",
            "monitoring-runner", f"{job['serviceId']}:{job['id']}",
        )
        if job["status"] == "SUCCEEDED":
            await _invalidate_cache(request, "services", "overview", "observability")
    return job
