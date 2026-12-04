"""Tạo lưu lượng đọc giới hạn cho Gateway HaloTicket trên máy local."""

import argparse
from collections import Counter
from contextlib import closing
from http.client import HTTPConnection
from time import monotonic, sleep


def run(duration):
    endpoints = ("/api/events?page=0&size=6", "/api/events/categories")
    phases = ((0.15, 1), (0.40, 2), (0.65, 3), (0.80, 5), (1.0, 2))
    statuses = Counter()
    start = monotonic()
    try:
        while (elapsed := monotonic() - start) < duration:
            rate = next(rate for end, rate in phases if elapsed < end * duration)
            path = endpoints[sum(statuses.values()) % len(endpoints)]
            sent = monotonic()
            try:
                with closing(HTTPConnection("127.0.0.1", 8888, timeout=2)) as conn:
                    conn.request("GET", path, headers={"User-Agent": "HaloTicket-Local-Monitoring"})
                    response = conn.getresponse()
                    statuses[response.status] += 1
            except OSError:
                statuses["connection error"] += 1
            sleep(max(0, min(1 / rate - (monotonic() - sent), duration - (monotonic() - start))))
    except KeyboardInterrupt:
        print("Đã dừng theo yêu cầu.")
    print("HTTP responses:", dict(statuses))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--local", action="store_true", help="Xác nhận Gateway 127.0.0.1:8888 là môi trường local.")
    parser.add_argument("--seconds", type=int, default=45, help="Thời gian chạy từ 5 đến 120 giây.")
    args = parser.parse_args()
    if not args.local or not 5 <= args.seconds <= 120:
        parser.error("Yêu cầu --local và --seconds từ 5 đến 120.")
    run(args.seconds)
