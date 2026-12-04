"""Internal risk scoring for a submitted Blog revision."""
import logging

from fastapi import APIRouter, Depends, HTTPException

from app.core.security import require_internal_scan_token
from app.services.observability.instrumentation import WORK_DURATION
from app.services.risk import blog, blog_content

log = logging.getLogger("ai.blog.scan")
router = APIRouter(include_in_schema=False, dependencies=[Depends(require_internal_scan_token)])


@router.post("/internal/blog-content-scan")
@WORK_DURATION.labels("sesiscan_blog").time()
def scan_blog(body: blog_content.BlogRevision):
    try:
        article = blog_content.extract(body)
    except (ValueError, RecursionError):
        raise HTTPException(status_code=422, detail="BLOG_SCAN_CONTENT_INVALID") from None
    try:
        return blog.assess(article, body.events)
    except Exception as failure:
        log.warning("Blog scan unavailable: %s", type(failure).__name__)
        raise HTTPException(status_code=503, detail="BLOG_SCAN_UNAVAILABLE") from None
