"""Tổng hợp sức khỏe, khả năng đáp ứng và hiệu năng từ các nguồn độc lập."""

import asyncio
import json
import math
from bisect import bisect_left
from datetime import datetime, timedelta, timezone
from itertools import accumulate
from urllib.parse import urlsplit, urlunsplit

from .cache import cached, remember
from .clients import Reading, normalized_values, number, prom_rows, response, scalar
from .signals import availability, service_id, utc_timestamp

RANGES = {"1h": (3600, 30), "6h": (21600, 60), "24h": (86400, 180),
          "7d": (604800, 900), "30d": (2592000, 3600)}

INVENTORY = {
    "api-gateway": ("gateway", 8888, True),
    "discovery-server": ("discovery", 8761, False),
    "ai-assistant-service": ("service", 8089, True),
    "booking-service": ("service", 8084, True),
    "event-service": ("service", 8082, True),
    "marketplace-service": ("service", 8088, True),
    "media-service": ("service", 8087, True),
    "notification-service": ("service", 8086, True),
    "payment-service": ("service", 8085, True),
    "ticket-service": ("service", 8083, True),
    "user-service": ("service", 8081, True),
    "postgres": ("database", 5432, False),
    "mongodb": ("database", 27017, False),
    "redis": ("cache", 6379, False),
    "kafka": ("broker", 29092, False),
    "keycloak": ("identity", 8080, False),
    "prometheus": ("observability", 9090, False),
    "loki": ("observability", 3100, False),
    "grafana": ("observability", 3000, False),
    "alloy": ("observability", 12345, False),
    "blackbox-exporter": ("observability", 9115, False),
}
ESSENTIAL = {"api-gateway", "discovery-server", "booking-service", "ticket-service", "payment-service"}
CHECKS = {
    "prometheus": ("Prometheus", "/-/ready"),
    "loki": ("Loki", "/ready"),
    "grafana": ("Grafana", "/api/health"),
    "alloy": ("Grafana Alloy", "/-/ready"),
    "blackbox-exporter": ("Blackbox Exporter", "/-/healthy"),
}
INVENTORY_PROFILE = tuple(sorted(INVENTORY.items()))
CPU = ('(100 * avg by (service) (process_cpu_usage{service!=""}) or '
       '100 * avg by (service) (rate(process_cpu_seconds_total{service!=""}[5m])))')
MEMORY = (
    'label_replace(sum by (service) (process_resident_memory_bytes{service!=""}), "memory_source", "PROCESS_RSS", "service", ".+") '
    'or on(service) label_replace(sum by (service) (jvm_memory_used_bytes{service!=""}), "memory_source", "JVM_USED", "service", ".+")'
)
PROBES = 'probe_success{service!="",domain="",probe_role!="delivery-health"}'
PROBE_DURATION = 'probe_duration_seconds{service!="",domain="",probe_role!="delivery-health"}'


def window(period, at=None):
    seconds, step = RANGES[period]
    end = datetime.fromtimestamp(int((at or datetime.now(timezone.utc)).timestamp()) // step * step, timezone.utc)
    return end - timedelta(seconds=seconds), end, step


def performance_window(period, start, end, at=None):
    if start is None and end is None:
        return window(period, at)
    if at is not None and end is not None and end.tzinfo is not None:
        end = min(end, at)
    if (start is None or end is None or not start.tzinfo or not end.tzinfo
            or not timedelta(minutes=1) <= end - start <= timedelta(days=30)
            or end > datetime.now(timezone.utc) + timedelta(minutes=1)):
        raise ValueError("Specify start and end with timezone, from one minute to 30 days")
    step = max(30, math.ceil((end - start).total_seconds() / 720))
    start = datetime.fromtimestamp(int(start.timestamp()), timezone.utc)
    end = datetime.fromtimestamp(int(end.timestamp()), timezone.utc)
    return start, end, step


def _instances(payload):
    if not payload:
        return {}
    entries = payload.get("applications", {}).get("application", [])
    if isinstance(entries, dict):
        entries = [entries]
    services = {}
    for app in entries:
        name = app.get("name", "").lower()
        try:
            service_id(name)
        except ValueError:
            continue
        instances = app.get("instance", [])
        if isinstance(instances, dict):
            instances = [instances]
        if instances:
            services[name] = next((item for item in instances if item.get("status") == "UP"), instances[0])
    return services


@cached("observability")
async def observability(sources):
    checks = await asyncio.gather(*(sources.read(name, path, check=True)
                                    for name, (_, path) in CHECKS.items()))
    data = [
        {"id": reading.source, "name": CHECKS[reading.source][0], "status": reading.status,
         "checkedAt": reading.collected_at}
        for reading in checks
    ]
    return response(data, checks)


@cached("service_resources", group="services")
async def service_resources(sources):
    cpu, memory = await asyncio.gather(sources.prom(CPU), sources.prom(MEMORY))
    rows = {}
    for reading, metric in ((cpu, "cpuPct"), (memory, "memoryBytes")):
        for name, value in normalized_values(reading, "service").items():
            rows.setdefault(name, {})[metric] = value
    for row in prom_rows(memory):
        labels = row.get("metric", {})
        if labels.get("service") in rows:
            rows[labels["service"]]["memorySource"] = labels.get("memory_source")
    return response(rows, (cpu, memory))


async def services(sources):
    return await remember(sources, "services", INVENTORY_PROFILE, lambda: _services(sources))


async def _services(sources):
    registry, probe, scrape, resources, latency, uptime = await asyncio.gather(
        sources.read("eureka", "/apps"),
        sources.prom(f"min by (service) ({PROBES})"),
        sources.prom('max by (service) (up{service!="",job!~".*(probe|blackbox).*",optional_exporter!="true"} '
                     'or (up{service!="",optional_exporter="true"} == 1))'),
        service_resources(sources),
        sources.prom(f"1000 * avg by (service) ({PROBE_DURATION})"),
        sources.prom('max by (service) (process_uptime_seconds or time() - process_start_time_seconds)'),
    )
    registry_rows = _instances(registry.data)
    values = [normalized_values(reading, "service") for reading in (probe, scrape, latency, uptime)]
    resource_rows = resources["data"] or {}
    inventory = set(INVENTORY).union(registry_rows, resource_rows, *(mapping.keys() for mapping in values))
    if registry.status == "CONNECTED" and hasattr(sources, "aggregate"):
        profile = tuple(sorted(registry_rows))
        previous = getattr(sources, "inventory_profile", None)
        sources.inventory_profile = profile
        if previous is not None and previous != profile:
            await sources.aggregate.invalidate("overview", "performance")
    rows = []
    for name in sorted(inventory):
        fallback = ("infrastructure", 9100, False) if name == "node-exporter" else ("service", None, name in registry_rows)
        kind, port, expects_registration = INVENTORY.get(name, fallback)
        instance = registry_rows.get(name, {})
        available, scraped, duration, live_for = (mapping.get(name) for mapping in values)
        usage = resource_rows.get(name, {})
        if not expects_registration:
            registration = "NOT_APPLICABLE"
        elif registry.status not in {"CONNECTED", "STALE_DATA"}:
            registration = "UNKNOWN"
        else:
            registration = "REGISTERED" if instance.get("status") == "UP" else "NOT_REGISTERED"
        if available == 0:
            status = "DOWN"
        elif available == 1 and registration == "NOT_REGISTERED":
            status = "DEGRADED"
        elif available == 1:
            status = "UP"
        elif name == "discovery-server" and registry.status == "CONNECTED":
            status = "UP"
        elif scraped == 1 and not expects_registration:
            status = "UP"
        else:
            status = "UNKNOWN"
        if isinstance(instance.get("port"), dict):
            port = instance["port"].get("$", port)
        rows.append({
            "id": name, "name": name, "kind": kind, "status": status, "eurekaStatus": registration,
            "scrapeStatus": "UP" if scraped == 1 else "DOWN" if scraped == 0 else "UNKNOWN",
            "endpointStatus": "UP" if available == 1 else "DOWN" if available == 0 else "UNKNOWN",
            "port": port, "instance": instance.get("hostName"), "cpuPct": usage.get("cpuPct"),
            "memoryBytes": usage.get("memoryBytes"), "memorySource": usage.get("memorySource"),
            "latencyMs": duration, "uptimeSeconds": live_for,
            "updatedAt": probe.collected_at if available is not None else registry.collected_at if instance else None,
        })
    resource_status = resources["status"]
    readings = (registry, probe, scrape, latency, uptime, Reading(
        None, resources["source"], resource_status, resources["collectedAt"], resources["lastSuccessfulAt"],
    ))
    return response(rows, readings, coverage=sum(row["status"] != "UNKNOWN" for row in rows) / len(rows))


def _average(rows, key):
    values = [row[key] for row in rows if row.get(key) is not None]
    return sum(values) / len(values) if values else None


def _grafana_link(value):
    try:
        url = urlsplit(value)
        if url.scheme in {"http", "https"} and url.hostname and url.username is None:
            return urlunsplit((url.scheme, url.netloc, url.path, "", ""))
    except ValueError:
        pass
    return None


async def overview(sources, certificates, active_alerts, log_statistics, *, scope):
    return await remember(
        sources, "overview", INVENTORY_PROFILE,
        lambda: _overview(sources, certificates, active_alerts, log_statistics), scope=scope,
    )


async def _overview(sources, certificates, active_alerts, log_statistics):
    inventory, coverage, stack, ssl, active, errors = await asyncio.gather(
        services(sources), uptime(sources, "30d", sla=True), observability(sources),
        certificates(), active_alerts(), log_statistics(),
    )
    rows = inventory["data"]
    by_status = {status: sum(row["status"] == status for row in rows)
                 for status in ("UP", "DOWN", "DEGRADED", "UNKNOWN")}
    essential = [row for row in rows if row["id"] in ESSENTIAL]
    if any(row["status"] in {"DOWN", "DEGRADED"} for row in essential):
        health = "DEGRADED"
    elif inventory["isStale"] or any(row["status"] == "UNKNOWN" for row in essential):
        health = "UNKNOWN"
    else:
        health = "HEALTHY"
    open_alerts = active["data"]
    if open_alerts and any(row.get("severity") == "critical" for row in open_alerts):
        health = "DEGRADED"
    data = {
        "health": health, "servicesTotal": len(rows), "servicesUp": by_status["UP"],
        "servicesDown": by_status["DOWN"], "servicesDegraded": by_status["DEGRADED"],
        "servicesUnknown": by_status["UNKNOWN"],
        "avgLatencyMs": _average(essential, "latencyMs"), "avgCpuPct": _average(rows, "cpuPct"),
        "uptimePct": coverage["data"]["uptimePct"] if coverage["dataCoverage"] == 1 else None,
        "historyCoverage30d": coverage["dataCoverage"],
        "sslValid": sum(row["status"] in {"ACTIVE_VALID", "EXPIRING"} for row in ssl["data"])
        if any(row["checkedAt"] for row in ssl["data"]) else None,
        "errorCount": (errors["data"] or {}).get("total"),
        "alertsOpen": len(open_alerts) if open_alerts is not None else None,
        "services": rows, "observability": stack["data"], "alerts": open_alerts,
        "grafanaUrl": _grafana_link(sources.settings.grafana_public_url),
    }
    parts = (inventory, coverage, stack, ssl, active, errors)
    warnings = list(dict.fromkeys(warning for part in parts for warning in part["warnings"]))
    stale = any(part["isStale"] for part in parts)
    status = "STALE_DATA" if stale else (
        "PARTIAL_DATA" if warnings and inventory["status"] == "CONNECTED" else inventory["status"]
    )
    return {**inventory, "data": data, "warnings": warnings, "status": status, "isStale": stale}


def _uptime_ttl(period, service=None, *, sla=False, at=None):
    return "sla" if sla else "chart_long" if period in {"7d", "30d"} else "chart_short"


@cached(_uptime_ttl, group="uptime")
async def uptime(sources, period, service=None, *, sla=False, at=None):
    start, end, step = window(period, at)
    duration = f"{step}s"
    cadence = 15
    required = {service_id(service)} if service else ESSENTIAL
    scoped = 'probe_success{domain="",probe_role!="delivery-health",service=~' + json.dumps("|".join(sorted(required))) + '}'
    fresh = f"min by (service) ({scoped} and (time() - timestamp({scoped}) <= {cadence}))"
    simultaneous = f"(min({fresh}) and on() (count({fresh}) == {len(required)}))"
    history = f"{simultaneous}[{duration}:{cadence}s]"
    latency = f"1000 * avg by (service) (avg_over_time({PROBE_DURATION}[{duration}]))"
    first = start + timedelta(seconds=step)
    ratios, counts, durations = await asyncio.gather(
        sources.prom(f"avg_over_time({history})", first, end, step),
        sources.prom(f"count_over_time({history})", first, end, step),
        sources.prom(latency, first, end, step),
    )

    def values(reading):
        return {stamp: number(raw) for row in prom_rows(reading) for stamp, raw in row.get("values", [])}

    data = availability(values(ratios), values(counts), start, end, step, cadence)
    coverage = data["coverage"]
    latencies = {}
    for row in prom_rows(durations):
        if row.get("metric", {}).get("service") not in required:
            continue
        for timestamp, value in row.get("values", []):
            parsed = number(value)
            if parsed is not None:
                latencies.setdefault(utc_timestamp(timestamp), []).append(parsed)
    for point in data["series"]:
        values = latencies.get(point["timestamp"], [])
        if values:
            point["latencyMs"] = sum(values) / len(values)
    return response(data, (ratios, counts, durations), coverage=coverage,
                    status="NO_DATA" if coverage == 0 and ratios.status == counts.status == "CONNECTED" else
                    "PARTIAL_DATA" if 0 < coverage < 1 and ratios.status == counts.status == "CONNECTED" else None)


def _http_queries(service, period):
    service_matcher = 'service!=""' if not service else "service=" + json.dumps(service_id(service))

    def rate(suffix, *, errors=False):
        return f"sum({_http_samples(suffix, service, period, 'rate', errors=errors)})"

    requests = rate("count")
    errors = rate("count", errors=True)
    return {
        "requestRatePerMinute": f"60 * {requests}",
        "errorRatePct": f"100 * (({errors}) or ({requests} * 0)) / ({requests} > 0)",
        "avgLatencyMs": f"1000 * {rate('sum')} / ({requests} > 0)",
        "jvmHeapPct": f'100 * sum(jvm_memory_used_bytes{{area="heap",{service_matcher}}}) / '
                      f'(sum(jvm_memory_max_bytes{{area="heap",{service_matcher}}} > 0) > 0)',
    }


def _latency_percentiles(reading):
    # Một truy vấn histogram gom bucket; nội suy tuyến tính cả ba phân vị từ cùng tập mẫu.
    histograms = {}
    for series in prom_rows(reading):
        try:
            bound = float(series["metric"]["le"])
        except (KeyError, TypeError, ValueError):
            continue
        if math.isnan(bound):
            continue
        for stamp, raw in series.get("values", []):
            count = number(raw)
            if count is not None:
                histograms.setdefault(stamp, {})[bound] = count
    for stamp, histogram in histograms.items():
        buckets = sorted(histogram)
        if len(buckets) < 2 or buckets[-1] != math.inf:
            continue
        counts = list(accumulate((histogram[bucket] for bucket in buckets), max))
        if counts[-1] <= 0:
            continue
        percentiles = {}
        for name, fraction in (("p50LatencyMs", .50), ("p95LatencyMs", .95), ("p99LatencyMs", .99)):
            rank = counts[-1] * fraction
            index = bisect_left(counts, rank, hi=len(counts) - 1)
            if index == len(buckets) - 1:
                value = buckets[-2]
            elif index == 0 and buckets[0] <= 0:
                value = buckets[0]
            else:
                low, previous = (buckets[index - 1], counts[index - 1]) if index else (0, 0)
                value = low + (buckets[index] - low) * (rank - previous) / (counts[index] - previous)
            percentiles[name] = 1000 * value
        yield stamp, percentiles


def _http_samples(suffix, service, period, operation, *, errors=False):
    matcher = 'service!=""' if not service else "service=" + json.dumps(service_id(service))
    uri = 'uri!~"/(metrics|actuator.*|health.*)|UNKNOWN|NOT_FOUND"'
    application_status = ',status=~"5.."' if errors else ""
    gateway_status = ',httpStatusCode=~"5.."' if errors else ""
    application = (f'{operation}(http_server_requests_seconds_{suffix}'
                   f'{{{matcher},service!="api-gateway",{uri}{application_status}}}[{period}])')
    if service and service != "api-gateway":
        return application
    gateway = (f'{operation}(spring_cloud_gateway_requests_seconds_{suffix}'
               f'{{service="api-gateway"{gateway_status}}}[{period}])')
    gateway = f'label_replace(label_replace({gateway}, "uri", "$1", "routeId", "(.+)"), "method", "$1", "httpMethod", "(.+)")'
    return gateway if service == "api-gateway" else f"({application} or {gateway})"


@cached("endpoints")
async def slow_endpoints(sources, period, service, end=None):
    labels = "service, method, uri"
    counts = f"sum by ({labels}) ({_http_samples('count', service, period, 'increase')})"
    errs = f"sum by ({labels}) ({_http_samples('count', service, period, 'increase', errors=True)})"
    buckets = _http_samples("bucket", service, period, "rate")
    rank = (f"topk(15, (1000 * histogram_quantile(0.95, sum by (le, {labels}) "
            f"({buckets}))) and on ({labels}) ({counts} >= 5))")
    ranked, volumes, errors = await asyncio.gather(
        sources.prom(rank, at=end), sources.prom(counts, at=end),
        sources.prom(f"100 * (({errs}) or ({counts} * 0)) / ({counts} > 0)", at=end),
    )

    def key(row):
        tags = row.get("metric", {})
        return tuple(tags.get(label) for label in ("service", "method", "uri"))

    by_count = {key(row): number(row["value"][1]) for row in prom_rows(volumes)}
    by_error = {key(row): number(row["value"][1]) for row in prom_rows(errors)}
    endpoints = []
    for row in prom_rows(ranked):
        tags = key(row)
        latency = number(row["value"][1])
        if latency is not None:
            endpoints.append({"serviceId": tags[0], "method": tags[1], "endpoint": tags[2],
                              "p95LatencyMs": latency, "requestCount": by_count.get(tags),
                              "errorRatePct": by_error.get(tags)})
    return response(endpoints, (ranked, volumes, errors))


@cached("performance")
async def performance(sources, period, service=None, start=None, end=None, *, at=None, resource_snapshot=None):
    start, end, step = performance_window(period, start, end, at)
    period = f"{int((end - start).total_seconds())}s"
    sample_window = f"{max(300, step * 2)}s"
    expressions = _http_queries(service, sample_window)
    buckets = "sum by (le) (" + _http_samples("bucket", service, sample_window, "rate") + ")"
    jvm_scope = 'service!=""' if not service else "service=" + json.dumps(service)
    jvm_expressions = {
        "heapUsedBytes": f'sum(jvm_memory_used_bytes{{area="heap",{jvm_scope}}})',
        "heapMaxBytes": f'sum(jvm_memory_max_bytes{{area="heap",{jvm_scope}}} > 0)',
        "nonHeapUsedBytes": f'sum(jvm_memory_used_bytes{{area="nonheap",{jvm_scope}}})',
        "threadCount": f"sum(jvm_threads_live_threads{{{jvm_scope}}})",
        "gcCount": f"sum(increase(jvm_gc_pause_seconds_count{{{jvm_scope}}}[{period}]))",
    }
    infrastructure = {
        "postgresConnections": "sum(pg_stat_database_numbackends)",
        "dbPoolActive": f"sum(hikaricp_connections_active{{{jvm_scope}}})",
        "dbPoolPending": f"sum(hikaricp_connections_pending{{{jvm_scope}}})",
        "redisMemoryBytes": "sum(redis_memory_used_bytes)",
        "redisHitRatePct": ("100 * sum(rate(redis_keyspace_hits_total[5m])) / "
                            "(sum(rate(redis_keyspace_hits_total[5m]) + rate(redis_keyspace_misses_total[5m])) > 0)"),
        "mongoOperationsPerSecond": "sum(rate(mongodb_ss_opcounters[5m]))",
        "kafkaMaxConsumerLag": "max(kafka_consumergroup_lag)",
    }
    chart_kind = "chart_long" if (end - start) > timedelta(days=1) else "chart_short"

    async def resources():
        if at is not None:
            return resource_snapshot or response([], (), status="NO_DATA")
        return await services(sources)

    chart, endpoints, resource_data, jvm_readings, extra_readings = await asyncio.gather(
        remember(sources, chart_kind, ("performance", "prometheus", start, end, step, service),
                 lambda: _performance_chart(sources, expressions, buckets, start, end, step), group="performance"),
        slow_endpoints(sources, period, service, end),
        resources(),
        asyncio.gather(*(sources.prom(query, at=end) for query in jvm_expressions.values())),
        asyncio.gather(*(sources.prom(query, at=end) for query in infrastructure.values())),
    )
    jvm = {name: scalar(reading) for name, reading in zip(jvm_expressions, jvm_readings)}
    data = {
        **chart["data"],
        "resources": [row for row in (resource_data["data"] or []) if not service or row["id"] == service],
        "jvm": jvm, "endpoints": endpoints["data"],
        "infrastructure": {name: scalar(reading) for name, reading in zip(infrastructure, extra_readings)},
    }
    warnings = list(dict.fromkeys((*chart["warnings"], *resource_data["warnings"], *endpoints["warnings"])))
    stale = any(item["isStale"] for item in (chart, resource_data, endpoints))
    status = "STALE_DATA" if stale else chart["status"]
    return {**response(data, jvm_readings, warnings=warnings, status=status),
            "source": chart["source"], "isStale": stale or any(item.status == "STALE_DATA" for item in jvm_readings),
            "collectedAt": chart["collectedAt"], "lastSuccessfulAt": chart["lastSuccessfulAt"]}


async def _performance_chart(sources, expressions, buckets, start, end, step):
    ranges, histogram = await asyncio.gather(
        asyncio.gather(*(sources.prom(query, start, end, step) for query in expressions.values())),
        sources.prom(buckets, start, end, step),
    )
    points = {}
    latest = {}
    for name, reading in zip(expressions, ranges):
        instant = None
        for row in prom_rows(reading):
            for stamp, raw in row.get("values", []):
                value = number(raw)
                points.setdefault(stamp, {"timestamp": utc_timestamp(stamp)})[name] = value
                if end.timestamp() - step < stamp <= end.timestamp():
                    instant = value
        latest[name] = instant
    latest.update(p50LatencyMs=None, p95LatencyMs=None, p99LatencyMs=None)
    latest_histogram = 0
    for stamp, quantiles in _latency_percentiles(histogram):
        points.setdefault(stamp, {"timestamp": utc_timestamp(stamp)}).update(quantiles)
        if end.timestamp() - step < stamp <= end.timestamp() and stamp > latest_histogram:
            latest.update(quantiles)
            latest_histogram = stamp
    data = {**latest, "series": [points[stamp] for stamp in sorted(points)]}
    return response(data, (*ranges, histogram),
                    status="NO_DATA" if not points and all(item.status == "CONNECTED" for item in ranges) else None)
