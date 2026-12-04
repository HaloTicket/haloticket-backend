"""Điểm vào của ai-assistant-service (FastAPI): khởi tạo cơ sở dữ liệu, đăng ký Eureka, gắn các router customer, organizer và admin."""
import asyncio
import ipaddress
import logging
import random
import sqlite3

import py_eureka_client.eureka_client as eureka_client
from fastapi import FastAPI, HTTPException, Request, Response
from prometheus_client import CONTENT_TYPE_LATEST, generate_latest
from contextlib import asynccontextmanager
from sqlalchemy import text
from app.core.config import settings
from app.core.errors import install_error_handlers
from app.db import session as db_session
from app.models.event_vector import EventVector
from app.api.endpoints import customer
from app.api.endpoints import organizer
from app.api.endpoints import admin
from app.api.endpoints import blog_content_scan, interaction_content_scan, notification_scan
from app.api.endpoints import monitoring, monitoring_operations
from app.services.observability.certificates import Certificates
from app.services.observability.clients import Sources
from app.services.observability.demo import setup as setup_monitoring_demo
from app.services.observability.instrumentation import ObserveRequests, configure_request_log

log = logging.getLogger("ai.main")


def _init_database():
    """Bật extension pgvector và tạo bảng. Cố gắng hết sức và có giới hạn thời gian (engine có connect timeout 5 giây); không bao giờ làm dừng service."""
    engine = db_session.engine
    if engine is None:
        log.warning("DATABASE_URL is not set: skipping database initialisation")
        return
    try:
        with engine.connect() as conn:
            conn.execute(text("CREATE EXTENSION IF NOT EXISTS vector;"))
            conn.commit()
    except Exception as e:
        log.warning("Could not enable vector extension: %s", type(e).__name__)
    try:
        db_session.Base.metadata.create_all(bind=engine)
    except Exception as e:
        log.warning("Could not create tables: %s", type(e).__name__)


async def _register_with_eureka():
    """Khởi động Eureka client trong nền với số lần thử và thời gian chờ có giới hạn."""
    for attempt in range(1, 11):
        try:
            await eureka_client.init_async(
                eureka_server=settings.eureka_server,
                app_name=settings.app_name,
                instance_port=settings.port,
                should_discover=False,
            )
            log.info("Eureka registration successful on attempt %s", attempt)
            return
        except asyncio.CancelledError:
            raise
        except Exception as e:
            log.warning("Eureka registration attempt %s/10 failed: %s", attempt, type(e).__name__)
            if attempt < 10:
                await asyncio.sleep(min(15, 0.5 * 2 ** (attempt - 1)) + random.uniform(0, 0.75))
    log.warning("Could not register with Eureka after 10 attempts. Service runs in standalone mode.")


async def _startup_tasks():
    """Tác vụ khởi động chạy nền: khởi tạo cơ sở dữ liệu (trong luồng riêng) rồi đăng ký Eureka; lỗi chỉ ghi log."""
    try:
        await asyncio.to_thread(_init_database)
    except Exception as e:
        log.warning("Database initialisation failed: %s", type(e).__name__)
    await _register_with_eureka()


@asynccontextmanager
async def lifespan(app: FastAPI):
    """Vòng đời ứng dụng: khi khởi động chạy tác vụ nền; khi tắt thì hủy tác vụ đó và gỡ đăng ký Eureka."""
    configure_request_log()
    app.state.monitoring_sources = Sources(settings)
    app.state.monitoring_demo = None
    try:
        app.state.monitoring_demo = await asyncio.to_thread(setup_monitoring_demo, settings)
    except (OSError, sqlite3.Error, ValueError) as exc:
        log.warning("Không thể mở kho dữ liệu giám sát demo: %s", type(exc).__name__)
    app.state.monitoring_certificates = Certificates(app.state.monitoring_sources)
    task = asyncio.create_task(_startup_tasks())
    try:
        yield
    finally:
        task.cancel()
        await asyncio.gather(task, return_exceptions=True)
        await app.state.monitoring_sources.close()
        try:
            await eureka_client.stop_async()
        except Exception as e:
            log.warning("Error stopping Eureka client: %s", type(e).__name__)

app = FastAPI(title="AI Assistant Service", lifespan=lifespan)
app.add_middleware(ObserveRequests)
install_error_handlers(app)

@app.get("/health")
async def health_check():
    """Endpoint kiểm tra sức khỏe cho gateway và Eureka: trả trạng thái UP và tên service."""
    return {"status": "UP", "service": settings.app_name}


@app.get("/metrics", include_in_schema=False)
async def prometheus_metrics(request: Request):
    try:
        address = ipaddress.ip_address(request.client.host if request.client else "")
    except ValueError as exc:
        raise HTTPException(404) from exc
    if not settings.monitoring_enabled or not (address.is_private or address.is_loopback):
        raise HTTPException(404)
    return Response(generate_latest(), headers={"Content-Type": CONTENT_TYPE_LATEST})

app.include_router(
    customer.router,
    prefix="/api/customer",
    tags=["Customer API"]
)

app.include_router(
    organizer.router,
    prefix="/api/organizer",
    tags=["Organizer API"]
)

app.include_router(
    admin.router,
    prefix="/api/admin",
    tags=["Admin API"]
)
app.include_router(monitoring.router, prefix="/api/admin", tags=["Admin Monitoring"])
app.include_router(monitoring_operations.router, prefix="/api/admin", tags=["Admin Monitoring"])
app.include_router(monitoring_operations.runner_router)

app.include_router(notification_scan.router)
app.include_router(blog_content_scan.router)
app.include_router(interaction_content_scan.router)
