import asyncio
import zlib
from types import SimpleNamespace

from redis.exceptions import ConnectionError

from app.core.config import Settings
from app.services.observability import cache, logs


class RedisMemory:
    def __init__(self):
        self.data = {"booking:hold:test": b"existing"}
        self.offline = False

    async def get(self, key):
        if self.offline:
            raise ConnectionError()
        return self.data.get(key)

    async def mget(self, keys):
        return [await self.get(key) for key in keys]

    async def eval(self, script, keys, key, value, ttl, headroom):
        self.data[key] = value.encode() if isinstance(value, str) else value
        return b"OK"

    async def aclose(self):
        pass


def test_single_flight_scope_shared_hits_and_targeted_invalidation():
    async def check():
        redis = RedisMemory()
        first, second = cache.MonitoringCache(Settings()), cache.MonitoringCache(Settings())
        first.redis = second.redis = redis
        calls = 0

        async def load():
            nonlocal calls
            calls += 1
            await asyncio.sleep(0)
            return {"status": "CONNECTED", "data": [calls]}

        result = await asyncio.gather(*(
            first.get("rules", "grafana", load) for _ in range(12)
        ))
        assert calls == 1 and all(item["data"] == [1] for item in result)
        assert (await second.get("rules", "grafana", load))["data"] == [1]
        assert (await first.get("ssl", [], load))["data"] == [2]
        await second.invalidate("rules")
        assert (await first.get("rules", "grafana", load))["data"] == [3]
        assert (await second.get("ssl", [], load))["data"] == [2]
        await first.get("rules", "grafana", load, scope=("reader", "other-subject"))
        assert calls == 4
        for offset in range(cache.SLOTS * 2):
            await first.get("endpoints", offset, load)
        assert sum(":slot:" in key for key in redis.data) <= cache.SLOTS
        assert redis.data["booking:hold:test"] == b"existing"
        await first.close()
        await second.close()

    asyncio.run(check())


def test_stale_while_revalidate_and_expiry_during_redis_outage(monkeypatch):
    async def check():
        now = 1000
        monkeypatch.setattr(cache, "time", SimpleNamespace(time=lambda: now, monotonic=lambda: now))
        monkeypatch.setattr(cache.random, "uniform", lambda _low, _high: 1)
        layer = cache.MonitoringCache(Settings(monitoring_cache_ttls={"logs": 4}))
        redis = layer.redis = RedisMemory()
        attempts = 0

        async def load():
            nonlocal attempts
            attempts += 1
            if attempts == 1:
                return {"status": "CONNECTED", "data": ["old"], "lastSuccessfulAt": "first"}
            return {"status": "DISCONNECTED", "data": None}

        assert (await layer.get("logs", "filter", load))["data"] == ["old"]
        assert not layer.inflight or all(task.done() for task in layer.inflight.values())
        redis.offline = True
        now += 5
        stale = await layer.get("logs", "filter", load)
        assert stale["isStale"] and stale["lastSuccessfulAt"] == "first"
        await asyncio.gather(*layer.inflight.values())
        now += 4
        assert (await layer.get("logs", "filter", load))["status"] == "STALE_DATA"
        now += 8
        assert (await layer.get("logs", "filter", load))["status"] == "DISCONNECTED"
        await layer.close()

    asyncio.run(check())


def test_loki_cache_contains_only_masked_projection():
    from app.api.endpoints.admin import mask_sensitive

    row = logs._entry({"service": "api-gateway", "level": "ERROR"}, 123,
                      '{"password":"secret-value","message":"email a@example.com; otp=123456",'
                      '"unmapped":"secret-extra","endpoint":"/test?token=another-secret"}', mask_sensitive)
    data = str(row)
    assert "secret-value" not in data and "secret-extra" not in data
    assert "a@example.com" not in data and "123456" not in data and "another-secret" not in data

    async def check():
        layer = cache.MonitoringCache(Settings())
        redis = layer.redis = RedisMemory()

        async def load():
            return {"data": row, "status": "CONNECTED"}

        await layer.get("logs", "secret-filter-that-must-not-appear", load)
        key = next(key for key in redis.data if ":slot:" in key)
        payload = zlib.decompress(redis.data[key]).decode()
        assert "secret-filter" not in key + payload
        assert "another-secret" not in payload
        await layer.close()

    asyncio.run(check())
