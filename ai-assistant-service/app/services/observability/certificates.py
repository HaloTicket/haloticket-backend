"""Đọc số liệu SSL từ Blackbox và kiểm tra TLS thủ công theo danh sách tên miền được phép."""

import asyncio
import socket
import ssl
from datetime import datetime, timezone

from .cache import remember
from .clients import Reading, now, normalized_values, number, prom_rows, response
from .service import window
from .signals import public_address, ssl_hostname, utc_timestamp


def domains(settings):
    return tuple(dict.fromkeys(value.strip().lower().removesuffix(".")
                              for value in settings.alert_ssl_domains.split(",") if value.strip()))


def _row(domain, expires, healthy, checked, issuer=None, protocol=None, issued=None, *, at=None):
    seconds = expires - (at or datetime.now(timezone.utc)).timestamp() if expires is not None else None
    if seconds is not None and seconds <= 0:
        status = "EXPIRED"
    elif healthy == 0:
        status = "ERROR"
    elif seconds is None:
        status = "UNKNOWN"
    elif seconds < 30 * 86400:
        status = "EXPIRING"
    else:
        status = "ACTIVE_VALID"
    return {"domain": domain, "status": status, "issuer": issuer, "protocol": protocol,
            "issuedAt": issued, "expiresAt": utc_timestamp(expires) if expires is not None else None,
            "daysRemaining": int(seconds // 86400) if seconds is not None else None,
            "checkedAt": checked}


def _handshake(domain, timeout):
    peers = socket.getaddrinfo(domain, 443, type=socket.SOCK_STREAM)
    if not peers:
        raise OSError("No addresses available")
    for _, _, _, _, address in peers:
        public_address(address[0])
    context = ssl.create_default_context()
    family, kind, protocol, _, peer = peers[0]
    with socket.socket(family, kind, protocol) as connection:
        connection.settimeout(timeout)
        connection.connect(peer)
        with context.wrap_socket(connection, server_hostname=domain) as tls:
            certificate = tls.getpeercert()
            issuer = next((value for item in certificate["issuer"] for attr, value in item
                           if attr == "commonName"), None)
            return _row(domain, ssl.cert_time_to_seconds(certificate["notAfter"]), 1, now(),
                        issuer, tls.version(), utc_timestamp(ssl.cert_time_to_seconds(certificate["notBefore"])))


class Certificates:
    def __init__(self, sources):
        self.sources = sources
        self.recent = {}

    async def check(self, supplied):
        domain = ssl_hostname(supplied, domains(self.sources.settings))
        async with self.sources.concurrency:
            try:
                timeout = max(1, min(self.sources.settings.monitoring_request_timeout, 8))
                row = await asyncio.to_thread(_handshake, domain, timeout)
            except (OSError, ValueError):
                row = _row(domain, None, 0, now())
        self.recent[domain] = row
        cache = getattr(self.sources, "aggregate", None)
        if cache and row["status"] in {"ACTIVE_VALID", "EXPIRING", "EXPIRED"}:
            await cache.invalidate("ssl", "overview")
        reading = Reading(row, "tls", "CONNECTED", row["checkedAt"], row["checkedAt"])
        return response(row, (reading,))

    async def current(self):
        allowed = domains(self.sources.settings)
        return await remember(self.sources, "ssl", allowed, lambda: self._current(allowed))

    async def _current(self, allowed):
        if not allowed:
            return response([], (Reading(None, "blackbox-exporter", "NOT_CONFIGURED"),))
        expiry, probes, stamps = await asyncio.gather(
            self.sources.prom('min by (domain) (probe_ssl_earliest_cert_expiry{domain!=""})'),
            self.sources.prom('min by (domain) (probe_success{domain!=""})'),
            self.sources.prom('max by (domain) (timestamp(probe_success{domain!=""}))'),
        )
        expiry_map = normalized_values(expiry, "domain")
        probe_map = normalized_values(probes, "domain")
        stamp_map = normalized_values(stamps, "domain")
        rows = []
        for domain in allowed:
            previous = self.recent.get(domain)
            stamp = stamp_map.get(domain)
            checked = utc_timestamp(stamp) if stamp is not None else None
            if previous and (not checked or previous["checkedAt"] > checked):
                rows.append(previous)
                continue
            rows.append(_row(domain, expiry_map.get(domain), probe_map.get(domain), checked,
                             previous.get("issuer") if previous and previous["expiresAt"] and expiry_map.get(domain)
                             and previous["expiresAt"] == utc_timestamp(expiry_map[domain]) else None))
        return response(rows, (expiry, probes, stamps),
                        status="NO_DATA" if not any(row["checkedAt"] for row in rows)
                        and probes.status == "CONNECTED" else None)

    async def history(self, period, *, at=None):
        return await remember(self.sources, "ssl_history", (period, domains(self.sources.settings), at),
                              lambda: self._history(period, at), group="ssl")

    async def _history(self, period, at=None):
        start, end, step = window(period, at)
        readings = await asyncio.gather(
            self.sources.prom('min by (domain) (probe_ssl_earliest_cert_expiry{domain!=""})', start, end, step),
            self.sources.prom('min by (domain) (probe_success{domain!=""})', start, end, step),
        )
        allowed = set(domains(self.sources.settings))
        points = []
        expiries = {}
        for row in prom_rows(readings[0]):
            domain = row.get("metric", {}).get("domain")
            for stamp, raw in row.get("values", []):
                expiries[domain, stamp] = number(raw)
        for row in prom_rows(readings[1]):
            domain = row.get("metric", {}).get("domain")
            if domain in allowed:
                points.extend(_row(domain, expiries.get((domain, stamp)), number(value), utc_timestamp(stamp), at=at)
                              for stamp, value in row.get("values", []))
        points.extend(row for row in self.recent.values()
                      if at is None or datetime.fromisoformat(row["checkedAt"]) <= at)
        points.sort(key=lambda item: item["checkedAt"], reverse=True)
        return response(points[:100], readings,
                        status="NO_DATA" if not points and readings[1].status == "CONNECTED" else None)
