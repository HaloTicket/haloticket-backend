"""Đánh giá nội dung thông báo nội bộ bằng bộ luật kiểm duyệt hiện có."""
from typing import Annotated

from fastapi import APIRouter, Depends
from pydantic import BaseModel, StringConstraints

from app.core.security import require_internal_scan_token
from app.services.observability.instrumentation import WORK_DURATION
from app.services.risk.engine import combine
from app.services.risk.rules import evaluate, load_rules

router = APIRouter(include_in_schema=False, dependencies=[Depends(require_internal_scan_token)])


class NotificationContent(BaseModel):
    title: Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=150)]
    message: Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=5000)]


@router.post("/internal/notification-content-scan")
@WORK_DURATION.labels("sesiscan_notification").time()
def scan_notification(body: NotificationContent):
    ruleset = load_rules()
    if ruleset is None:
        return {"status": "UNAVAILABLE"}

    findings = evaluate({"title": body.title, "description": body.message}, ruleset)
    result = combine(findings, [], "skipped", [], ruleset.version)
    return {
        "status": "COMPLETE",
        "level": result["risk_level"],
        "score": result["risk_score"],
        "findings": result["reasons"],
    }
