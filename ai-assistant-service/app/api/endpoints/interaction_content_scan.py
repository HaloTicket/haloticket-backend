"""Endpoint nội bộ có xác thực để SesiScan phân tích nội dung tương tác."""
from fastapi import APIRouter, Depends
from pydantic import AliasChoices, BaseModel, ConfigDict, Field, StrictBool, field_validator

from app.core.security import require_internal_scan_token
from app.services.observability.instrumentation import WORK_DURATION
from app.services.risk import interaction


router = APIRouter(include_in_schema=False, dependencies=[Depends(require_internal_scan_token)])
MAX_CONTENT_LENGTH = 2000


class InteractionContent(BaseModel):
    model_config = ConfigDict(extra="forbid")

    content: str | None = Field(default=None, max_length=MAX_CONTENT_LENGTH)
    has_media: StrictBool = Field(validation_alias=AliasChoices("hasMedia", "has_media"))

    @field_validator("content")
    @classmethod
    def validate_content_length(cls, value: str | None) -> str | None:
        # Dùng cùng giới hạn độ dài với API gửi nội dung, tính theo số đơn vị mã UTF-16 của Java String.
        if value is not None and len(value.encode("utf-16-le")) // 2 > MAX_CONTENT_LENGTH:
            raise ValueError("content exceeds 2000 UTF-16 code units")
        return value


@router.post("/internal/interaction-content-scan")
@WORK_DURATION.labels("sesiscan_interaction").time()
def scan_interaction(body: InteractionContent):
    return interaction.assess(body.content, body.has_media)
