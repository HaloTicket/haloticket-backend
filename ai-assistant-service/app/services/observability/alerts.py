"""Quản lý quy tắc Grafana từ các tín hiệu định sẵn và kết nối Notification Service."""

import asyncio
import json
import re
from uuid import uuid4

from pydantic import BaseModel, Field, field_validator
from typing import Literal

from .cache import cached, remember
from .clients import Reading, response
from .signals import service_id

RULE_API_VERSION = "rules.alerting.grafana.app/v1beta1"
RULE_API = f"/apis/{RULE_API_VERSION}/namespaces/default/alertrules"
APP_FOLDER = "haloticket-monitoring"
OWNED = "haloticket-admin"
SIGNALS = {
    "CPU_HIGH": ('100 * avg by (service) (process_cpu_usage{scope})', "gt"),
    "MEMORY_HIGH": ('100 * sum by (service) (jvm_memory_used_bytes{heap}) / '
                    'sum by (service) (jvm_memory_max_bytes{heap} > 0)', "gt"),
    "ERROR_RATE_HIGH": ('100 * (sum by (service) (rate(http_server_requests_seconds_count{errors}[5m])) '
                         'or (sum by (service) (rate(http_server_requests_seconds_count{scope}[5m])) * 0)) / '
                         'sum by (service) (rate(http_server_requests_seconds_count{scope}[5m])) '
                         'and on(service) sum by (service) (increase(http_server_requests_seconds_count{scope}[5m])) >= 5', "gt"),
    "P95_LATENCY_HIGH": ('1000 * histogram_quantile(0.95, sum by (le, service) '
                         '(rate(http_server_requests_seconds_bucket{scope}[5m]))) and on(service) '
                         'sum by (service) (increase(http_server_requests_seconds_count{scope}[5m])) >= 5', "gt"),
    "SERVICE_DOWN": ('min by (service) (probe_success{probe})', "lt"),
    "SSL_EXPIRY": ('(min by (domain) (probe_ssl_earliest_cert_expiry{domain}) - time()) / 86400', "lt"),
    "KAFKA_LAG": ('max(kafka_consumergroup_lag)', "gt"),
    "DB_POOL": ('max by (service) (hikaricp_connections_pending{scope})', "gt"),
    "LOG_ERROR_SPIKE": ('sum by (service) (count_over_time({loki}[5m]))', "gt"),
    "DATASOURCE_DOWN": ('min by (job, service) (up{scope})', "lt"),
}


class RuleInput(BaseModel):
    name: str = Field(min_length=1, max_length=120)
    signal: Literal["CPU_HIGH", "MEMORY_HIGH", "ERROR_RATE_HIGH", "P95_LATENCY_HIGH", "SERVICE_DOWN",
                    "SSL_EXPIRY", "KAFKA_LAG", "DB_POOL", "LOG_ERROR_SPIKE", "DATASOURCE_DOWN"]
    serviceId: str | None = Field(default=None, pattern=r"^[a-z0-9][a-z0-9-]{0,79}$")
    threshold: float = Field(ge=0, le=1_000_000)
    durationSeconds: int = Field(default=300, ge=0, le=86400)
    intervalSeconds: Literal[30, 60, 120, 300] = 60
    cooldownSeconds: int = Field(default=300, ge=0, le=86400)
    severity: Literal["critical", "high", "warning", "medium", "info"]
    enabled: bool = True
    channelIds: list[Literal["email", "telegram", "zalo"]] = Field(default_factory=list, max_length=3)

    @field_validator("severity", mode="before")
    @classmethod
    def normalize_severity(cls, value):
        if isinstance(value, str):
            value = value.lower()
            return "info" if value == "low" else value
        return value


def _grafana_rule(data, uid, version=None):
    selector = ('service=' + json.dumps(service_id(data.serviceId))
                if data.serviceId else 'service!=""')
    expression, comparator = SIGNALS[data.signal]
    expression = expression.format(
        scope=f"{{{selector}}}", errors=f'{{{selector},status=~"5.."}}',
        heap=f'{{{selector},area="heap"}}', probe=f'{{{selector},domain="",probe_role!="delivery-health"}}',
        domain='{domain!=""}', loki=f'{{{selector},level="ERROR"}}',
    )
    datasource = "loki" if data.signal == "LOG_ERROR_SPIKE" else "prometheus"
    metadata = {"name": uid, "annotations": {"grafana.app/folder": APP_FOLDER,
                                            "grafana.com/provenance": "api"}}
    if version is not None:
        metadata["resourceVersion"] = version
    spec = {
        "title": data.name, "trigger": {"interval": f"{data.intervalSeconds}s"},
        "for": f"{data.durationSeconds}s", "paused": not data.enabled,
        "noDataState": "NoData", "execErrState": "Error",
        "labels": {"severity": data.severity, "managed_by": OWNED, "signal": data.signal,
                   "delivery_channels": ",".join(data.channelIds),
                   "cooldown_seconds": str(data.cooldownSeconds)},
        "annotations": {"summary": data.name, "haloticket_config": data.model_dump_json()},
        "expressions": {
            "A": {"datasourceUID": datasource, "relativeTimeRange": {"from": "10m", "to": "0s"},
                  "model": {"expr": expression, "refId": "A", "instant": True, "range": False,
                            "queryType": "instant", "intervalMs": 1000, "maxDataPoints": 43200}},
            "C": {"source": True, "model": {"type": "threshold", "expression": "A", "refId": "C",
                                           "conditions": [{
                                               "evaluator": {"type": comparator, "params": [data.threshold]},
                                               "operator": {"type": "and"}, "query": {"params": ["C"]},
                                               "reducer": {"type": "last", "params": []}, "type": "query",
                                           }]}},
        },
    }
    return {"apiVersion": RULE_API_VERSION, "kind": "AlertRule", "metadata": metadata, "spec": spec}


def _rule(row):
    spec = row.get("spec", {})
    tags = spec.get("labels", {})
    managed = tags.get("managed_by") != OWNED
    config = {}
    expressions = spec.get("expressions") or {}
    condition = next((expression.get("model", {}).get("conditions", [])[0].get("evaluator", {})
                      for expression in expressions.values()
                      if expression.get("source") and expression.get("model", {}).get("conditions")), {})
    values = condition.get("params") or []
    threshold = values[0] if values and isinstance(values[0], (int, float)) else None
    datasource = next((expression["datasourceUID"] for expression in expressions.values()
                       if expression.get("datasourceUID") not in (None, "__expr__", "-100")), None)
    if not managed:
        try:
            config = RuleInput.model_validate_json(spec.get("annotations", {}).get("haloticket_config", "")).model_dump()
        except ValueError:
            pass
    return {
        "signal": tags.get("signal"), "serviceId": tags.get("service"), "severity": tags.get("severity", "warning"),
        "threshold": threshold, "comparison": condition.get("type"), "datasource": datasource,
        "durationSeconds": _duration(spec.get("for")),
        "intervalSeconds": _duration((spec.get("trigger") or {}).get("interval")), "cooldownSeconds": None,
        "channelIds": [], **config,
        "id": row.get("metadata", {}).get("name"), "name": spec.get("title"),
        "enabled": not spec.get("paused", False), "managed": managed,
    }


def _duration(value):
    if not value or not re.fullmatch(r"(?:\d+[hms])+", value):
        return None
    return sum(int(amount) * {"h": 3600, "m": 60, "s": 1}[unit]
               for amount, unit in re.findall(r"(\d+)([hms])", value))


def _grafana_auth(sources):
    token = sources.settings.grafana_service_account_token
    return f"Bearer {token}" if token else None


@cached("rules")
async def list_rules(sources):
    authorization = _grafana_auth(sources)
    if not authorization:
        return response(None, (Reading(None, "grafana", "NOT_CONFIGURED"),))
    reading = await sources.read("grafana", RULE_API, params={"limit": 100})
    data = [_masked(_rule(row)) for row in reading.data.get("items", [])] if isinstance(reading.data, dict) else None
    return response(data, (reading,))


async def write_rule(sources, method, body=None, uid=None):
    authorization = _grafana_auth(sources)
    if not authorization:
        return response(None, (Reading(None, "grafana", "NOT_CONFIGURED"),)), 503
    path = RULE_API
    version = None
    if uid is not None:
        path += "/" + uid
        current, status = await sources.forward("grafana", path, authorization=authorization)
        if status >= 400:
            return response(None, (current,)), status
        if current.data.get("spec", {}).get("labels", {}).get("managed_by") != OWNED:
            return response(None, (current,), warnings=("Repository-provisioned rule",)), 409
        version = current.data.get("metadata", {}).get("resourceVersion")
    payload = _grafana_rule(body, uid or uuid4().hex, version) if body else None
    reading, status = await sources.forward("grafana", path, method=method, authorization=authorization, body=payload)
    if 200 <= status < 300:
        sources.clear_cache()
        await sources.aggregate.invalidate("rules", "active", "overview")
    data = _rule(reading.data) if isinstance(reading.data, dict) and "spec" in reading.data and status < 300 else None
    return response(data, (reading,)), status


async def notification(sources, path, authorization, method="GET", body=None):
    reading, status = await sources.forward("notification", "/api/internal/monitoring/admin" + path,
                                            method=method, authorization=authorization, body=body)
    if method != "GET" and 200 <= status < 300:
        await sources.aggregate.invalidate("active", "deliveries", "overview")
    return response(reading.data if status < 300 else None, (reading,)), status


def _masked(value):
    from app.api.endpoints.admin import mask_sensitive

    if isinstance(value, str):
        return mask_sensitive(value)
    if isinstance(value, list):
        return [_masked(item) for item in value]
    if isinstance(value, dict):
        return {key: _masked(item) for key, item in value.items()
                if not re.search(r"token|password|passwd|secret|api.?key|authorization|cookie|otp|recipient", key, re.I)}
    return value


async def deliveries(sources, authorization, *, scope):
    async def load():
        result, _ = await notification(sources, "/alert-deliveries", authorization)
        return _masked(result)

    return await remember(sources, "deliveries", "notification", load, scope=scope)


async def active_alerts(sources, authorization, *, scope=None):
    async def load():
        return _masked(await _active_alerts(sources, authorization))

    if not scope:
        return await load()
    return await remember(sources, "active", ("grafana", "notification"), load, scope=scope)


async def _active_alerts(sources, authorization):
    persisted, _ = await notification(sources, "/alerts", authorization)
    if not _grafana_auth(sources):
        if persisted["status"] == "CONNECTED":
            persisted["status"] = "PARTIAL_DATA"
        return {**persisted, "warnings": [*persisted["warnings"], "Grafana evaluation status is not configured"]}
    manager, evaluator = await asyncio.gather(
        sources.read("grafana", "/api/alertmanager/grafana/api/v2/alerts"),
        sources.read("grafana", "/api/prometheus/grafana/api/v1/rules"),
    )
    if manager.data is None and evaluator.data is None:
        return {**persisted, "status": "PARTIAL_DATA" if persisted["data"] is not None else "DISCONNECTED",
                "warnings": [*persisted["warnings"], "Grafana evaluation status is unavailable"]}
    stored = persisted["data"] or []
    by_fingerprint = {row.get("fingerprint"): row for row in stored if row.get("fingerprint")}
    result = {}
    for alert in manager.data or []:
        fingerprint = alert.get("fingerprint")
        tags = alert.get("labels", {})
        name = tags.get("alertname", "")
        states = {"DatasourceNoData": "NO_DATA", "DatasourceError": "ERROR"}
        state = states.get(name, "SILENCED" if alert.get("status", {}).get("state") == "suppressed" else "FIRING")
        row = {
            "id": fingerprint, "name": name, "status": state, "severity": tags.get("severity", "warning"),
            "serviceId": tags.get("service"), "message": alert.get("annotations", {}).get("summary"),
            "startedAt": alert.get("startsAt"), "updatedAt": alert.get("updatedAt"),
            "canAcknowledge": False,
        }
        if fingerprint in by_fingerprint:
            persisted_alert = by_fingerprint[fingerprint]
            row.update(id=persisted_alert["id"], acknowledgedAt=persisted_alert.get("acknowledgedAt"),
                       canAcknowledge=True)
        if fingerprint:
            result[fingerprint] = row
    if isinstance(evaluator.data, dict):
        for group in evaluator.data.get("data", {}).get("groups", []):
            for rule in group.get("rules", []):
                for instance in rule.get("alerts", []):
                    if instance.get("state") != "pending":
                        continue
                    tags = instance.get("labels", {})
                    service = tags.get("service")
                    name = tags.get("alertname", rule.get("name"))
                    key = f"pending:{rule.get('uid', name)}:{service or ''}:{instance.get('activeAt', '')}"
                    result[key] = {
                        "id": key, "name": name, "serviceId": service, "status": "PENDING",
                        "severity": tags.get("severity", "warning"), "startedAt": instance.get("activeAt"),
                        "updatedAt": rule.get("lastEvaluation"), "canAcknowledge": False,
                    }
    if manager.data is None:
        for row in stored:
            result[row["id"]] = {**row, "canAcknowledge": True}
    return response(list(result.values())[:100], (manager, evaluator), warnings=persisted["warnings"])
