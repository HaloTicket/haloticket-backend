"""API quản trị dùng chung các chức năng giám sát độc lập với AI."""

import asyncio
import csv
import io
from datetime import datetime
from functools import wraps
from typing import Annotated, Literal

from fastapi import APIRouter, Depends, HTTPException, Path, Query, Request, Response
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field

from app.core.config import settings
from app.core.security import require_admin, roles_of
from app.services.observability import alerts, logs, service
from app.services.observability.clients import response
from app.services.observability.demo_seed import SCENARIOS
from app.services.observability.instrumentation import record_admin_action
from app.services.observability.operations import (
    control_state, monitoring_enabled, monitoring_paused_at, save_snapshot_view, snapshot_view,
)
from app.services.observability.signals import csv_value

def monitoring_permission(role):
    def require_scope(request: Request, claims: Annotated[dict, Depends(require_admin)]):
        if settings.monitoring_scoped_roles_enabled:
            allowed = {"MONITORING_" + role, "ROLE_MONITORING_" + role}
            if not roles_of(claims).intersection(allowed):
                raise HTTPException(403, detail={"code": "MONITORING_PERMISSION_REQUIRED"})
        request.state.monitoring_scope = (claims.get("iss"), claims.get("sub"), tuple(sorted(roles_of(claims))))
    return Depends(require_scope)


def require_monitoring():
    if not monitoring_enabled(settings):
        raise HTTPException(503, detail={"code": "MONITORING_DISABLED"})


router = APIRouter(prefix="/monitoring", dependencies=[monitoring_permission("READ")])
live_router = APIRouter(dependencies=[Depends(require_monitoring)])

Period = Literal["1h", "6h", "24h", "7d", "30d"]
LogPeriod = Literal["15m", "1h", "6h", "24h", "7d", "30d"]
Identifier = Annotated[str, Path(pattern=r"^[a-zA-Z0-9_-]{1,128}$")]
Service = Annotated[str, Path(pattern=r"^[a-z0-9][a-z0-9-]{0,79}$")]
ServiceQuery = Annotated[str | None, Query(alias="serviceId", pattern=r"^[a-z0-9][a-z0-9-]{0,79}$")]


def sources(request: Request):
    return request.app.state.monitoring_sources


def authorization(request: Request):
    return request.headers.get("authorization")


def scope(request: Request, permission="READ"):
    return (permission, *request.state.monitoring_scope)


def frozen_view(name):
    def decorate(load):
        @wraps(load)
        async def read(request: Request):
            if "demoScenario" in request.query_params:
                return await load(request)
            enabled, generation = control_state(settings)
            if not enabled:
                saved = await asyncio.to_thread(snapshot_view, settings, name)
                if saved is not None:
                    return saved
                if name in {"services", "observability", "alerts"}:
                    overview_snapshot = await asyncio.to_thread(snapshot_view, settings, "overview")
                    if overview_snapshot and (overview_snapshot.get("data") or {}).get(name) is not None:
                        return {**overview_snapshot, "data": overview_snapshot["data"][name]}
                return response(None, (), status="NO_DATA")
            result = await load(request)
            if result.get("data") is not None and not result.get("isStale"):
                await asyncio.to_thread(save_snapshot_view, settings, name, result, generation)
            return result
        return read
    return decorate


async def performance_data(request, period, service_id=None, start=None, end=None):
    paused_at = monitoring_paused_at(settings)
    resources = await asyncio.to_thread(snapshot_view, settings, "services") if paused_at is not None else None
    return await service.performance(sources(request), period, service_id, start, end,
                                     at=paused_at, resource_snapshot=resources)


async def demo_data(request, operation, *args):
    scenario = request.query_params.get("demoScenario")
    if scenario is None:
        return None
    store = getattr(request.app.state, "monitoring_demo", None)
    if store is None:
        raise HTTPException(404, detail={"code": "MONITORING_DEMO_DISABLED"})
    if scenario not in SCENARIOS:
        raise HTTPException(422, detail={"code": "INVALID_MONITORING_SCENARIO"})

    def execute():
        session = store.session(scenario)
        return getattr(session, operation)(*args)

    try:
        return await asyncio.to_thread(execute)
    except LookupError as exc:
        raise HTTPException(404, detail={"code": "DEMO_RECORD_NOT_FOUND"}) from exc


@router.get("/demo-availability")
async def demo_availability(request: Request):
    enabled = getattr(request.app.state, "monitoring_demo", None) is not None
    return {"enabled": enabled, "scenarios": SCENARIOS if enabled else []}


@router.get("/overview")
@frozen_view("overview")
async def overview(request: Request):
    demo = await demo_data(request, "overview")
    if demo is not None:
        return demo
    clients = sources(request)
    auth = authorization(request)
    read_scope = scope(request)
    log_scope = scope(request, "OVERVIEW")
    return await service.overview(
        clients,
        request.app.state.monitoring_certificates.current,
        lambda: alerts.active_alerts(clients, auth, scope=read_scope),
        lambda: logs.statistics(clients, LogFilters(level="ERROR", range="24h"), auth, scope=log_scope),
        scope=read_scope,
    )


@router.get("/issue-count")
async def issue_count(request: Request):
    if not monitoring_enabled(settings):
        return {"count": 0}
    clients = sources(request)
    inventory, stack, active = await asyncio.gather(
        service.services(clients), service.observability(clients),
        alerts.active_alerts(clients, authorization(request), scope=scope(request)),
    )
    issues = {row["id"] for row in inventory["data"] if row["status"] in {"DOWN", "DEGRADED"}}
    issues.update(row["id"] for row in stack["data"] if row["status"] == "DISCONNECTED")
    issues.update(row.get("serviceId") or ("alert:" + str(row["id"])) for row in active["data"] or []
                  if row.get("status") in {"FIRING", "ERROR"} and not row.get("acknowledgedAt"))
    return {"count": len(issues)}


@live_router.post("/refresh")
async def refresh(request: Request):
    clients = sources(request)
    if not await clients.aggregate.manual_refresh():
        raise HTTPException(429, detail={"code": "MONITORING_REFRESH_RATE_LIMIT"})
    clients.clear_cache()
    return {"refreshed": True}


@router.get("/observability")
@frozen_view("observability")
async def observability(request: Request):
    demo = await demo_data(request, "rows", "obs")
    if demo is not None:
        return demo
    return await service.observability(sources(request))


@router.get("/uptime")
async def uptime(request: Request, range: Period = "24h"):
    demo = await demo_data(request, "uptime", range)
    if demo is not None:
        return demo
    return await service.uptime(sources(request), range, at=monitoring_paused_at(settings))


@router.get("/services")
@frozen_view("services")
async def list_services(request: Request):
    demo = await demo_data(request, "rows", "services")
    if demo is not None:
        return demo
    return await service.services(sources(request))


@router.get("/services/{service_id}")
async def get_service(request: Request, service_id: Service):
    result = await list_services(request)
    row = next((item for item in (result["data"] or []) if item["id"] == service_id), None)
    if row is None:
        if not monitoring_enabled(settings) and "demoScenario" not in request.query_params:
            return response(None, (), status="NO_DATA")
        raise HTTPException(404, detail={"code": "UNKNOWN_SERVICE"})
    return {**result, "data": row}


@router.get("/services/{service_id}/metrics")
async def service_metrics(request: Request, service_id: Service, range: Period = "24h"):
    demo = await demo_data(request, "performance", range, service_id)
    if demo is not None:
        return demo
    return await performance_data(request, range, service_id)


@router.get("/services/{service_id}/history")
async def service_history(request: Request, service_id: Service, range: Period = "24h"):
    demo = await demo_data(request, "uptime", range, service_id)
    if demo is not None:
        return demo
    return await service.uptime(sources(request), range, service_id, at=monitoring_paused_at(settings))


@router.get("/performance")
@router.get("/metrics")
async def performance(request: Request, range: Period = "24h", service_id: ServiceQuery = None,
                      start: datetime | None = None, end: datetime | None = None):
    try:
        demo = await demo_data(request, "performance", range, service_id, start, end)
        if demo is not None:
            return demo
        return await performance_data(request, range, service_id, start, end)
    except ValueError as exc:
        raise HTTPException(422, detail={"code": "INVALID_METRIC_RANGE", "message": str(exc)}) from exc


@router.get("/endpoints")
async def endpoints(request: Request, range: Period = "24h", service_id: ServiceQuery = None):
    demo = await demo_data(request, "endpoints", service_id)
    if demo is not None:
        return demo
    return await service.slow_endpoints(sources(request), range, service_id, end=monitoring_paused_at(settings))


class LogFilters:
    def __init__(
        self,
        service: ServiceQuery = None,
        level: Literal["ERROR", "WARN", "INFO", "DEBUG", "TRACE", "AUDIT"] | None = None,
        query: Annotated[str, Query(max_length=200)] = "",
        correlation: Annotated[str, Query(alias="correlationId", max_length=128)] = "",
        request_id: Annotated[str, Query(alias="requestId", max_length=128)] = "",
        http_status: Annotated[int | None, Query(alias="httpStatus", ge=100, le=599)] = None,
        source: Literal["audit", "loki", "application", "infrastructure"] = "loki",
        range: LogPeriod = "1h",
        start: datetime | None = None,
        end: datetime | None = None,
        limit: Annotated[int, Query(ge=1, le=500)] = 50,
        cursor: Annotated[int | None, Query(ge=0, le=9_999_999_999_999_999_999)] = None,
    ):
        self.service, self.level, self.query = service, level, query
        self.correlation, self.request_id, self.http_status = correlation, request_id, http_status
        self.source = "audit" if level == "AUDIT" else source
        self.period, self.start, self.end, self.limit, self.cursor = range, start, end, limit, cursor


def historical_log_filters(request: Request, filters: Annotated[LogFilters, Depends()]):
    if "demoScenario" not in request.query_params:
        paused_at = monitoring_paused_at(settings)
        if paused_at is not None and (
            filters.end is None or (filters.end.tzinfo is not None and filters.end > paused_at)
        ):
            filters.end = paused_at
    return filters


@router.get("/logs", dependencies=[monitoring_permission("LOG_READ")])
async def search_logs(request: Request, filters: Annotated[LogFilters, Depends(historical_log_filters)]):
    try:
        demo = await demo_data(request, "log_page", filters)
        if demo is not None:
            return demo
        return await logs.search(sources(request), filters, authorization(request), scope=scope(request, "LOG_READ"))
    except ValueError as exc:
        raise HTTPException(422, detail={"code": "INVALID_LOG_QUERY", "message": str(exc)}) from exc


@router.get("/logs/statistics", dependencies=[monitoring_permission("LOG_READ")])
async def log_statistics(request: Request, filters: Annotated[LogFilters, Depends(historical_log_filters)]):
    try:
        demo = await demo_data(request, "log_statistics", filters)
        if demo is not None:
            return demo
        return await logs.statistics(sources(request), filters, authorization(request),
                                     scope=scope(request, "LOG_READ"))
    except ValueError as exc:
        raise HTTPException(422, detail={"code": "INVALID_LOG_QUERY", "message": str(exc)}) from exc


@router.get("/logs/correlation/{correlation_id}", dependencies=[monitoring_permission("LOG_READ")])
async def correlated_logs(request: Request, filters: Annotated[LogFilters, Depends(historical_log_filters)], correlation_id: Identifier):
    filters.correlation = correlation_id
    return await search_logs(request, filters)


@router.get("/logs/export", dependencies=[monitoring_permission("LOG_READ"), monitoring_permission("LOG_EXPORT")])
async def export_logs(request: Request, filters: Annotated[LogFilters, Depends(historical_log_filters)]):
    filters.limit = min(filters.limit, 500)
    result = await search_logs(request, filters)
    if result["data"] is None:
        raise HTTPException(503, detail={"code": "LOG_SOURCE_UNAVAILABLE"})
    output = io.StringIO()
    columns = ("timestamp", "service", "level", "correlationId", "requestId", "source", "message")
    writer = csv.writer(output)
    writer.writerow(columns)
    for entry in result["data"]["entries"]:
        writer.writerow(csv_value(entry.get(key)) for key in columns)
    return Response(content="\ufeff" + output.getvalue(), media_type="text/csv",
                    headers={"Content-Disposition": 'attachment; filename="haloticket-logs.csv"',
                             "Cache-Control": "no-store"})


class CheckDomain(BaseModel):
    domain: str = Field(min_length=1, max_length=254)


@router.get("/ssl")
@frozen_view("ssl")
async def ssl_status(request: Request):
    demo = await demo_data(request, "ssl")
    if demo is not None:
        return demo
    return await request.app.state.monitoring_certificates.current()


@live_router.post("/ssl/check")
async def check_ssl(request: Request, data: CheckDomain):
    try:
        demo = await demo_data(request, "mutate", "ssl", data.domain)
        if demo is not None:
            return demo
        return await request.app.state.monitoring_certificates.check(data.domain)
    except ValueError as exc:
        raise HTTPException(422, detail={"code": "DOMAIN_NOT_ALLOWED"}) from exc


@router.get("/ssl/history")
async def ssl_history(request: Request, range: Period = "7d"):
    demo = await demo_data(request, "ssl", range)
    if demo is not None:
        return demo
    return await request.app.state.monitoring_certificates.history(range, at=monitoring_paused_at(settings))


def payload(result, status):
    if status in (204, 205):
        return Response(status_code=status)
    return JSONResponse(result, status_code=status)


async def write_rule(request, method, data=None, rule_id=None):
    operation = {"POST": "create", "PUT": "update", "DELETE": "delete"}[method]
    demo = await demo_data(request, "mutate", operation, data.model_dump() if data else None, rule_id)
    if demo is not None:
        return payload(demo, 204 if method == "DELETE" else 200)
    result, status = await alerts.write_rule(sources(request), method, data, rule_id)
    if status < 300:
        resource = (result["data"] or {}).get("id") or rule_id
        claims = getattr(request.state, "claims", {})
        record_admin_action(f"MONITORING_RULE_{method}", claims.get("sub"), resource)
    return payload(result, status)


@router.get("/alert-rules")
@frozen_view("alert-rules")
async def alert_rules(request: Request):
    demo = await demo_data(request, "rows", "rules")
    if demo is not None:
        return demo
    return await alerts.list_rules(sources(request))


@live_router.post("/alert-rules", dependencies=[monitoring_permission("RULE_WRITE")])
async def create_alert_rule(request: Request, data: alerts.RuleInput):
    return await write_rule(request, "POST", data)


@live_router.put("/alert-rules/{rule_id}", dependencies=[monitoring_permission("RULE_WRITE")])
async def update_alert_rule(request: Request, rule_id: Identifier, data: alerts.RuleInput):
    return await write_rule(request, "PUT", data, rule_id)


@live_router.delete("/alert-rules/{rule_id}", dependencies=[monitoring_permission("RULE_WRITE")])
async def delete_alert_rule(request: Request, rule_id: Identifier):
    return await write_rule(request, "DELETE", rule_id=rule_id)


async def _notification(request, path, method="GET", body=None):
    value, status = await alerts.notification(sources(request), path, authorization(request), method, body)
    return value if method == "GET" else payload(value, status)


@router.get("/alerts")
@frozen_view("alerts")
async def active_alerts(request: Request):
    demo = await demo_data(request, "active")
    if demo is not None:
        return demo
    return await alerts.active_alerts(sources(request), authorization(request), scope=scope(request))


@router.get("/alerts/history")
@frozen_view("alerts/history")
async def alert_history(request: Request):
    demo = await demo_data(request, "rows", "alerts")
    if demo is not None:
        return demo
    return await _notification(request, "/alerts/history")


@live_router.post("/alerts/{alert_id}/acknowledge", dependencies=[monitoring_permission("ALERT_ACK")])
async def acknowledge(request: Request, alert_id: Identifier):
    demo = await demo_data(request, "mutate", "ack", None, alert_id)
    if demo is not None:
        return demo
    return await _notification(request, f"/alerts/{alert_id}/acknowledge", "POST")


class Channel(BaseModel):
    id: Literal["email", "telegram", "zalo"]
    enabled: bool
    recipients: list[Annotated[str, Field(min_length=1, max_length=254)]] = Field(max_length=10)


class Channels(BaseModel):
    channels: list[Channel] = Field(max_length=3)


class TestChannel(BaseModel):
    channelId: Literal["email", "telegram", "zalo"]


@router.get("/alert-channels")
@frozen_view("alert-channels")
async def alert_channels(request: Request):
    demo = await demo_data(request, "rows", "channels")
    if demo is not None:
        return demo
    return await _notification(request, "/alert-channels")


@live_router.put("/alert-channels", dependencies=[monitoring_permission("CHANNEL_WRITE")])
async def update_channels(request: Request, data: Channels):
    demo = await demo_data(request, "mutate", "channels", [channel.model_dump() for channel in data.channels])
    if demo is not None:
        return demo
    return await _notification(request, "/alert-channels", "PUT", data.model_dump())


@live_router.post("/alert-channels/test", dependencies=[monitoring_permission("SEND_TEST")])
async def test_channel(request: Request, data: TestChannel):
    demo = await demo_data(request, "mutate", "test", None, data.channelId)
    if demo is not None:
        return demo
    return await _notification(request, "/alert-channels/test", "POST", data.model_dump())


@router.get("/alert-deliveries")
@frozen_view("alert-deliveries")
async def deliveries(request: Request):
    demo = await demo_data(request, "rows", "deliveries")
    if demo is not None:
        return demo
    return await alerts.deliveries(sources(request), authorization(request), scope=scope(request))


router.include_router(live_router)
