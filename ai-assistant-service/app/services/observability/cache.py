"""Cache kết quả đã tổng hợp từ các nguồn giám sát."""

import asyncio
import hashlib
import json
import random
import time
import zlib
from collections import OrderedDict
from functools import wraps
from uuid import uuid4

from fastapi import HTTPException
from redis.asyncio import Redis
from redis.exceptions import RedisError


TTLS = {
    "overview": 15, "observability": 10, "services": 10, "service_resources": 15,
    "performance": 15, "chart_short": 30, "chart_long": 180,
    "endpoints": 30, "sla": 300, "log_stats": 10, "logs": 8,
    "ssl": 300, "ssl_history": 60, "active": 5, "rules": 60, "deliveries": 15,
}
SLOTS = 64
MAX_PAYLOAD = 32 * 1024
MAX_JSON = 512 * 1024
SUCCESS = {"CONNECTED", "PARTIAL_DATA", "NO_DATA"}

# Kiểm tra bộ nhớ ngay trước khi ghi để không làm Redis phải đẩy key nghiệp vụ.
SAFE_SET = """
local info = redis.call('INFO', 'memory')
local used = tonumber(string.match(info, 'used_memory:(%d+)'))
local max = tonumber(string.match(info, 'maxmemory:(%d+)'))
if not used or not max or (max > 0 and used + string.len(ARGV[1]) + tonumber(ARGV[3]) >= max) then
    return 0
end
return redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[2])
"""


def _fingerprint(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, default=str).encode()).hexdigest()


def _expired_result(value):
    return {**value, "status": "STALE_DATA", "isStale": True,
            "warnings": [*value.get("warnings", []), "Kết quả lưu tạm từ lần thu thập thành công trước đó."]}


class MonitoringCache:
    def __init__(self, settings):
        environment = _fingerprint(settings.monitoring_cache_environment)[:16]
        self.prefix = f"haloticket:monitoring:v1:{environment}:live:"
        self.source_configuration = _fingerprint((
            settings.prometheus_url, settings.loki_url, settings.grafana_url,
            settings.alloy_url, settings.blackbox_url, settings.eureka_server,
            settings.notification_monitoring_url, settings.alert_ssl_domains,
            bool(settings.grafana_service_account_token),
        ))
        self.enabled = settings.monitoring_redis_cache_enabled
        self.ttls = settings.monitoring_cache_ttls
        self.stale_seconds = max(0, min(settings.monitoring_cache_stale_seconds, 600))
        self.headroom = max(4, settings.monitoring_cache_redis_headroom_mb) * 1024**2
        self.redis = Redis.from_url(settings.redis_url, max_connections=8, socket_timeout=0.2,
                                    socket_connect_timeout=0.2) if self.enabled and settings.redis_url else None
        self.retry_at = 0.0
        self.local = OrderedDict()
        self.generations = {}
        self.pending = {}
        self.inflight = {}
        self.refresh_at = 0.0

    async def close(self):
        tasks = tuple(self.inflight.values())
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)
        if self.redis:
            await self.redis.aclose()

    async def _redis(self, method, *args):
        if self.redis is None or time.monotonic() < self.retry_at:
            return None
        try:
            return await asyncio.wait_for(getattr(self.redis, method)(*args), 0.35)
        except (RedisError, OSError, TimeoutError):
            self.retry_at = time.monotonic() + 5
            return None

    async def _set(self, key, payload, ttl):
        return await self._redis("eval", SAFE_SET, 1, key, payload, ttl, self.headroom)

    async def _generation(self, group):
        names = ("all",) if group == "all" else ("all", group)
        for name in names:
            pending = self.pending.get(name)
            if pending and await self._set(self.prefix + "generation:" + name, pending, 86400):
                if self.pending.get(name) == pending:
                    self.pending.pop(name, None)
        values = await self._redis("mget", [self.prefix + "generation:" + name for name in names])
        if values is not None:
            for name, value in zip(names, values):
                if name not in self.pending:
                    self.generations[name] = value.decode() if value else "0"
        return tuple(self.generations.get(name, "0") for name in names)

    async def invalidate(self, *groups):
        for group in groups:
            self.pending[group] = self.generations[group] = uuid4().hex
        for group in groups:
            await self._generation(group)

    async def manual_refresh(self):
        now = time.monotonic()
        if now < self.refresh_at:
            return False
        self.refresh_at = now + 5
        await self.invalidate("all")
        return True

    async def get(self, category, params, load, *, group=None, scope="admin:read"):
        if not self.enabled:
            return await load()
        group = group or category
        generation = await self._generation(group)
        identity = _fingerprint((category, group, scope, self.source_configuration, params, generation))
        slot = self.prefix + "slot:" + str(int(identity[:8], 16) % SLOTS)
        candidate = self.local.get(identity)
        if candidate is None or time.time() > candidate[1]:
            payload = await self._redis("get", slot)
            if payload:
                try:
                    row = json.loads(zlib.decompressobj().decompress(payload, MAX_JSON + 1))
                    if (isinstance(row, list) and len(row) == 4 and row[0] == identity
                            and isinstance(row[1], (int, float)) and isinstance(row[2], (int, float))
                            and isinstance(row[3], dict)):
                        candidate = row
                except (ValueError, TypeError, IndexError, zlib.error):
                    pass
        now = time.time()
        if candidate and now <= candidate[1]:
            return candidate[3]
        if candidate and now > candidate[2]:
            candidate = None

        ttl = max(1, min(self.ttls.get(category, TTLS[category]), 600))
        task = self.inflight.get(identity)
        if task is None:
            # Giới hạn cả công việc đang đợi khi nhiều bộ lọc mới đến cùng lúc.
            if len(self.inflight) >= 32:
                if candidate:
                    return _expired_result(candidate[3])
                raise HTTPException(503, detail={"code": "MONITORING_BUSY"})
            task = asyncio.create_task(self._fill(identity, slot, ttl, candidate, load))
            self.inflight[identity] = task
            task.add_done_callback(lambda done: self._done(identity, done))
        if candidate and now <= candidate[1] + min(ttl / 2, 30):
            return _expired_result(candidate[3])
        return await asyncio.shield(task)

    def _done(self, identity, task):
        self.inflight.pop(identity, None)
        if not task.cancelled():
            task.exception()

    async def _fill(self, identity, slot, ttl, previous, load):
        try:
            value = await load()
        except HTTPException as exc:
            if exc.status_code >= 500 and previous and time.time() <= previous[2]:
                return _expired_result(previous[3])
            raise
        if value.get("status") not in SUCCESS or value.get("isStale") or value.get("data") is None:
            return _expired_result(previous[3]) if previous and time.time() <= previous[2] else value
        if previous and time.time() <= previous[2] and value["status"] == "PARTIAL_DATA":
            if (previous[3]["status"] == "CONNECTED"
                    and any("DISCONNECTED" in item for item in value.get("warnings", []))):
                return _expired_result(previous[3])
        fresh_until = time.time() + ttl * random.uniform(0.9, 1.1)
        stale_for = min(self.stale_seconds, ttl * 3)
        record = (identity, fresh_until, fresh_until + stale_for, value)
        try:
            data = json.dumps(record, ensure_ascii=False, allow_nan=False).encode()
        except (TypeError, ValueError):
            return value
        if len(data) > MAX_JSON:
            return value
        payload = zlib.compress(data, 3)
        if len(payload) <= MAX_PAYLOAD:
            self.local[identity] = record
            self.local.move_to_end(identity)
            if len(self.local) > 16:
                self.local.popitem(last=False)
            await self._set(slot, payload, int(ttl * 1.1 + stale_for) + 1)
        return value


async def remember(sources, category, params, load, *, group=None, scope="admin:read"):
    cache = getattr(sources, "aggregate", None)
    if cache is None:
        return await load()
    return await cache.get(category, params, load, group=group, scope=scope)


def cached(category, *, group=None):
    def decorate(function):
        @wraps(function)
        async def wrapped(sources, *args, **kwargs):
            kind = category(*args, **kwargs) if callable(category) else category
            return await remember(sources, kind, (args, kwargs),
                                  lambda: function(sources, *args, **kwargs), group=group)
        return wrapped
    return decorate
