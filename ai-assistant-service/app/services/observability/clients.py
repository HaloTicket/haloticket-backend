"""Quản lý kết nối và giới hạn truy vấn đến các API giám sát nội bộ."""

import asyncio
import logging
import math
from collections import OrderedDict
from dataclasses import dataclass
from datetime import datetime, timezone
from time import monotonic

import httpx

from .cache import MonitoringCache

logger = logging.getLogger(__name__)


@dataclass(frozen=True)
class Reading:
    data: object
    source: str
    status: str
    collected_at: str | None = None
    last_successful_at: str | None = None


def now():
    return datetime.now(timezone.utc).isoformat()


def response(data, readings, *, coverage=None, warnings=(), status=None):
    readings = tuple(readings)
    successful = [item for item in readings if item.status == "CONNECTED"]
    stale = any(item.status == "STALE_DATA" for item in readings)
    if status is None:
        if stale:
            status = "STALE_DATA"
        elif successful:
            status = "CONNECTED" if len(successful) == len(readings) else "PARTIAL_DATA"
        else:
            status = next((item.status for item in readings if item.status != "NOT_CONFIGURED"),
                          "NOT_CONFIGURED")
    failures = [f"{item.source}: {item.status}" for item in readings if item.status != "CONNECTED"]
    return {
        "data": data,
        "source": ", ".join(dict.fromkeys(item.source for item in readings)),
        "status": status,
        "collectedAt": max((item.collected_at for item in readings if item.collected_at), default=None),
        "lastSuccessfulAt": max((item.last_successful_at for item in readings if item.last_successful_at), default=None),
        "isStale": stale,
        "dataCoverage": coverage,
        "warnings": [*failures, *warnings],
        "errorCode": "SOURCE_UNAVAILABLE" if status == "DISCONNECTED" else None,
    }


class Sources:
    def __init__(self, settings, transport=None):
        self.settings = settings
        self.urls = {
            "prometheus": settings.prometheus_url,
            "loki": settings.loki_url,
            "grafana": settings.grafana_url,
            "alloy": settings.alloy_url,
            "blackbox-exporter": settings.blackbox_url,
            "eureka": settings.eureka_server,
            "notification": settings.notification_monitoring_url,
            "gateway": settings.internal_api_base_url,
        }
        limit = max(1, min(settings.monitoring_max_concurrency, 20))
        self.concurrency = asyncio.Semaphore(limit)
        pool = httpx.Limits(max_connections=limit, max_keepalive_connections=limit)
        self.client = httpx.AsyncClient(
            timeout=max(0.5, min(settings.monitoring_request_timeout, 15)),
            follow_redirects=False,
            transport=transport or httpx.AsyncHTTPTransport(limits=pool, retries=1, trust_env=False),
            trust_env=False,
        )
        self.ttl = max(1.0, min(settings.monitoring_cache_ttl, 60.0))
        self.cache = OrderedDict()
        self.inflight = {}
        self.cache_epoch = 0
        self.aggregate = MonitoringCache(settings)

    async def close(self):
        await self.aggregate.close()
        for task in self.inflight.values():
            task.cancel()
        await asyncio.gather(*tuple(self.inflight.values()), return_exceptions=True)
        await self.client.aclose()

    def clear_cache(self):
        self.cache_epoch += 1
        self.cache.clear()

    async def read(self, source, path, *, params=None, cache=True, check=False):
        if not self.settings.monitoring_enabled or not self.urls[source]:
            return Reading(None, source, "NOT_CONFIGURED")
        if not cache:
            return await self._retrieve(source, path, params, check)
        key = (source, path, tuple(sorted((params or {}).items())), check, self.cache_epoch)
        previous = self.cache.get(key)
        if previous and monotonic() - previous[0] < self.ttl:
            return previous[1]
        task = self.inflight.get(key)
        if task is None:
            task = asyncio.create_task(self._refill(key, params, previous))
            self.inflight[key] = task
        return await asyncio.shield(task)

    async def _refill(self, key, params, previous):
        source, path, _, check, epoch = key
        try:
            fresh = await self._retrieve(source, path, params, check)
            if fresh.status == "CONNECTED" and epoch == self.cache_epoch:
                self.cache[key] = (monotonic(), fresh)
                self.cache.move_to_end(key)
                while len(self.cache) > 128:
                    self.cache.popitem(last=False)
            elif previous and monotonic() - previous[0] < self.ttl * 8:
                snapshot = previous[1]
                return Reading(snapshot.data, source, "STALE_DATA", fresh.collected_at, snapshot.last_successful_at)
            return fresh
        finally:
            self.inflight.pop(key, None)

    async def _retrieve(self, source, path, params, check):
        headers = {"Accept": "application/json"}
        if source == "grafana" and self.settings.grafana_service_account_token:
            headers["Authorization"] = "Bearer " + self.settings.grafana_service_account_token
        stamped = now()
        async with self.concurrency:
            try:
                result = await self.client.get(self.urls[source].rstrip("/") + path, params=params, headers=headers)
                result.raise_for_status()
                payload = True if check else result.json()
                if isinstance(payload, dict) and payload.get("status") == "error":
                    raise ValueError("Datasource rejected query")
            except (httpx.HTTPError, ValueError) as exc:
                logger.info("Observability read failed for %s (%s)", source, type(exc).__name__)
                return Reading(None, source, "DISCONNECTED", stamped)
        return Reading(payload, source, "CONNECTED", stamped, stamped)

    async def prom(self, expression, start=None, end=None, step=None, *, at=None):
        params = {"query": expression}
        path = "/api/v1/query"
        if start is not None:
            params.update(start=start.timestamp(), end=end.timestamp(), step=step)
            path += "_range"
        elif at is not None:
            params["time"] = at.timestamp()
        return await self.read("prometheus", path, params=params)

    async def forward(self, source, path, *, method="GET", authorization=None, body=None, params=None):
        if not self.settings.monitoring_enabled or not self.urls[source]:
            return Reading(None, source, "NOT_CONFIGURED"), 503
        headers = {"Accept": "application/json"}
        if authorization:
            headers["Authorization"] = authorization
        stamped = now()
        async with self.concurrency:
            try:
                result = await self.client.request(method, self.urls[source].rstrip("/") + path,
                                                   params=params, json=body, headers=headers)
                payload = result.json() if result.content else None
                status = "CONNECTED" if result.is_success else "DISCONNECTED"
                return Reading(payload, source, status, stamped, stamped if result.is_success else None), result.status_code
            except (httpx.HTTPError, ValueError) as exc:
                logger.info("Observability request failed for %s (%s)", source, type(exc).__name__)
                return Reading(None, source, "DISCONNECTED", stamped), 503


def prom_rows(reading):
    data = reading.data
    if isinstance(data, dict):
        return data.get("data", {}).get("result", [])
    return []


def number(value):
    try:
        value = float(value)
        return value if math.isfinite(value) else None
    except (ValueError, TypeError):
        return None


def normalized_values(reading, label):
    return {
        entry["metric"][label]: number(entry["value"][1])
        for entry in prom_rows(reading)
        if label in entry.get("metric", {}) and len(entry.get("value", [])) == 2
    }


def scalar(reading):
    return next((number(entry["value"][1]) for entry in prom_rows(reading)
                 if len(entry.get("value", [])) == 2), None)
