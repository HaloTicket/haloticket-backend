"""Runner Compose chạy trên máy chủ và chỉ kết nối với API qua loopback."""

import argparse
import json
import logging
import os
import re
import shutil
import subprocess
from pathlib import Path
from time import monotonic, sleep
from urllib.error import HTTPError
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener
from uuid import UUID, uuid4

from .operations import (
    COOLDOWN_SECONDS, POWER_CONTROL_SERVICES, RESTARTABLE_SERVICES, RUNNER_API_PREFIX, SERVICE_ACTIONS,
    restart_runner_token,
)

log = logging.getLogger("monitoring.restart_runner")


class Compose:
    def __init__(self, command, directory, services):
        self.command, self.directory, self.services = command, directory, services
        self.docker_command = command[:command.index("compose")]
        self.environment = dict(os.environ)
        for key in ("DOCKER_CONTEXT", "DOCKER_HOST", "MONITORING_RUNNER_TOKEN"):
            self.environment.pop(key, None)

    def run(self, *arguments, timeout):
        return self._run(self.command, *arguments, timeout=timeout)

    def _run(self, command, *arguments, timeout):
        return subprocess.run(
            [*command, *arguments], cwd=self.directory, env=self.environment,
            capture_output=True, text=True, errors="replace", timeout=timeout,
        )

    def restart(self, service):
        return self.operate("restart", service)

    def operate(self, action, service):
        supported = RESTARTABLE_SERVICES if action == "restart" else POWER_CONTROL_SERVICES
        if action not in SERVICE_ACTIONS or service not in self.services or service not in supported:
            return "RESTART_CONTAINER_NOT_FOUND"
        try:
            containers = self.run("ps", "--all", "--quiet", service, timeout=8)
            if containers.returncode:
                return "RESTART_COMMAND_FAILED"
            if not containers.stdout.strip():
                return "RESTART_CONTAINER_NOT_FOUND"
            if action == "restart":
                result = self.run("restart", "--no-deps", "--timeout", "10", service, timeout=45)
            else:
                # Compose start có thể bật cả phụ thuộc. Dùng đúng ID do project trả về.
                container_ids = containers.stdout.split()
                if any(not re.fullmatch(r"[0-9a-f]{64}", container_id) for container_id in container_ids):
                    return "RESTART_CONTAINER_NOT_FOUND"
                options = ("--time", "10") if action == "stop" else ()
                result = self._run(self.docker_command, "container", action, *options, *container_ids, timeout=45)
            return "RESTART_COMMAND_FAILED" if result.returncode else None
        except subprocess.TimeoutExpired:
            # Hết thời gian chờ có thể đồng nghĩa Docker vẫn đang xử lý.
            return "RESTART_COMMAND_TIMEOUT"
        except OSError:
            return "RESTART_COMMAND_FAILED"


class DoNotRedirect(HTTPRedirectHandler):
    def redirect_request(self, request, fp, code, msg, headers, newurl):
        return None


def run_runner(compose, port, token):
    opener = build_opener(ProxyHandler({}), DoNotRedirect())
    runner_id = str(uuid4())
    base_url = f"http://127.0.0.1:{port}{RUNNER_API_PREFIX}"
    headers = {"Content-Type": "application/json", "Authorization": f"Bearer {token}"}

    def send(path, data):
        request = Request(base_url + path, json.dumps({"runnerId": runner_id, **data}).encode(), headers)
        with opener.open(request, timeout=4) as response:
            return json.loads(response.read(8192))

    unavailable = False
    last_restart = {}
    log.info("Danh sách dịch vụ được runner điều khiển: %s", ", ".join(sorted(compose.services)))
    while True:
        try:
            result = send("/poll", {"serviceIds": sorted(compose.services), "powerControl": True})
            job = result["restartRequest"]
            unavailable = False
        except (OSError, ValueError, KeyError, TypeError) as exc:
            if not unavailable:
                log.warning("Mất kết nối API runner (%s)", type(exc).__name__)
                unavailable = True
            sleep(3)
            continue
        if job is None:
            sleep(2)
            continue
        try:
            request_id = UUID(job["id"])
            service = job["serviceId"]
            action = job.get("action", "restart")
            if (request_id.version != 4 or job["status"] != "RUNNING"
                    or service not in compose.services or action not in SERVICE_ACTIONS):
                raise ValueError("Invalid service action")
        except (ValueError, KeyError, AttributeError, TypeError):
            log.warning("API runner trả về lệnh điều khiển dịch vụ không hợp lệ")
            sleep(2)
            continue

        now = monotonic()
        if action == "restart" and service in last_restart and now - last_restart[service] < COOLDOWN_SECONDS:
            code = "RESTART_RUNNER_COOLDOWN"
        else:
            if action == "restart":
                last_restart[service] = now
            code = compose.operate(action, service)
        log.info("Yêu cầu %s (%s) cho %s kết thúc với kết quả %s", request_id, action, service, code or "SUCCEEDED")

        # Cổng API có thể gián đoạn trong lúc chính ai-assistant-service khởi động lại.
        for attempt in range(5):
            try:
                send(f"/restart-requests/{request_id}/result", {"code": code})
                break
            except HTTPError as exc:
                if exc.code in {404, 409, 422}:
                    log.warning("API từ chối kết quả yêu cầu %s (HTTP %s)", request_id, exc.code)
                    break
            except (OSError, ValueError):
                pass
            if attempt == 4:
                log.warning("Chưa xác nhận được kết quả yêu cầu %s", request_id)
            else:
                sleep(2)


def main():
    parser = argparse.ArgumentParser(description="Run confirmed start, stop, and restart requests for local Compose services.")
    parser.add_argument("--project-name", required=True, help="Name of the running Compose project")
    parser.add_argument("--services", nargs="+", choices=RESTARTABLE_SERVICES, required=True)
    parser.add_argument("--compose-file", type=Path, default=Path(__file__).resolve().parents[4] / "docker-compose.yml")
    parser.add_argument("--api-port", type=int, default=8089, help="Loopback port of ai-assistant-service")
    docker_host = "npipe:////./pipe/docker_engine" if os.name == "nt" else "unix:///var/run/docker.sock"
    parser.add_argument("--docker-host", default=docker_host, help="Local Docker socket")
    args = parser.parse_args()

    token = restart_runner_token()
    docker = shutil.which("docker")
    compose_file = args.compose_file.resolve()
    if not token:
        parser.error("MONITORING_RUNNER_TOKEN must contain 43 to 128 URL-safe characters")
    if not docker or not compose_file.is_file():
        parser.error("Docker CLI and a local Compose file are required")
    if not 1 <= args.api_port <= 65535 or not re.fullmatch(r"[a-z0-9][a-z0-9_-]*", args.project_name):
        parser.error("Invalid Compose project name or API port")
    if not args.docker_host.startswith(("unix:///", "npipe:////./pipe/")):
        parser.error("Only local Docker sockets are supported")

    command = (docker, "--host", args.docker_host, "compose", "--project-name", args.project_name, "-f", str(compose_file))
    compose = Compose(command, compose_file.parent, set(args.services))
    try:
        running = compose.run("ps", "--all", "--services", timeout=15)
    except (OSError, subprocess.TimeoutExpired):
        parser.error("Could not connect to local Docker Compose")
    if running.returncode or not compose.services.issubset(running.stdout.splitlines()):
        parser.error("The Compose project must have containers for all selected services")

    logging.basicConfig(level=logging.INFO)
    try:
        run_runner(compose, args.api_port, token)
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
