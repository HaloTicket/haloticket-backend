"""Admin analytics workspace routes. SQL and operational actions use separate entry points."""
import asyncio
from typing import Annotated, Literal
from uuid import UUID

from fastapi import APIRouter, Depends, HTTPException, Query, Request, Response
from pydantic import BaseModel, ConfigDict, Field, StringConstraints

from app.api.endpoints.admin_intel import _actor, _admin_sub, _health
from app.core.errors import AiError, ai_error, AI_INPUT_INVALID, AI_UNAVAILABLE
from app.core.ratelimit import rate_limit
from app.services.admin_intel import analytics_operations as operations, analytics_store as store, upstream
from app.services.ai import analysis_service

router = APIRouter(prefix="/analytics")
Language = Literal["vi", "en"]
Chart = Literal["table", "bar", "horizontal", "line", "pie"]
AlertId = Annotated[str, StringConstraints(min_length=1, max_length=220)]


class QueryRequest(BaseModel):
    model_config = ConfigDict(str_strip_whitespace=True, extra="forbid")
    question: str = Field(min_length=1, max_length=1000)
    lang: Language = "vi"


class PinRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    query_id: UUID
    chart_type: Chart = "table"


class RenameRequest(BaseModel):
    model_config = ConfigDict(str_strip_whitespace=True, extra="forbid")
    title: str = Field(min_length=1, max_length=200)


class AlertsRequest(BaseModel):
    alert_ids: list[AlertId] = Field(min_length=1, max_length=operations.MAX_ALERT_BATCH)
    lang: Language = "vi"


class ConfirmActionRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    alert_id: AlertId
    preview: str = Field(pattern=r"^[a-f0-9]{64}$")
    request_id: UUID
    confirmed: Literal[True]


def missing(code: str, message: str) -> AiError:
    return AiError(code, 404, message)


def require_query(owner: str, query_id: UUID) -> dict:
    record = store.get_query(owner, query_id)
    if record is None:
        raise missing("QUERY_NOT_FOUND", "Không tìm thấy truy vấn đã lưu.")
    return record


def require_pin(owner: str, pin_id: str) -> dict:
    record = store.get_pin(owner, pin_id)
    if record is None:
        raise missing("PIN_NOT_FOUND", "Không tìm thấy báo cáo đã ghim.")
    return record


@router.get("/schema")
def schema():
    try:
        description = analysis_service.engine_for("analysis").schema_description()
    except (AiError, HTTPException):
        raise
    except Exception as failure:
        raise ai_error(AI_UNAVAILABLE) from failure
    if not description:
        raise ai_error(AI_UNAVAILABLE)
    return {"schema": description}


@router.get("/queries")
def queries(http: Request, response: Response):
    response.headers["Cache-Control"] = "private, no-store"
    return {"queries": store.list_queries(_admin_sub(http))}


@router.post("/queries", dependencies=[Depends(rate_limit("data_analysis"))])
def analyze(body: QueryRequest, http: Request, response: Response):
    response.headers["Cache-Control"] = "private, no-store"
    owner = _admin_sub(http)
    result = analysis_service.analyze_workspace(body.question, body.lang, _actor(http))
    return store.save_query(owner, body.question, result)


@router.get("/queries/{query_id}")
def query(query_id: UUID, http: Request, response: Response):
    response.headers["Cache-Control"] = "private, no-store"
    return require_query(_admin_sub(http), query_id)


@router.delete("/queries/{query_id}", status_code=204)
def delete_query(query_id: UUID, http: Request):
    if not store.delete_query(_admin_sub(http), query_id):
        raise missing("QUERY_NOT_FOUND", "Không tìm thấy truy vấn đã lưu.")


@router.get("/pins")
def pins(http: Request, response: Response):
    response.headers["Cache-Control"] = "private, no-store"
    return {"pins": store.list_pins(_admin_sub(http))}


@router.get("/pins/{pin_id}")
def pin(pin_id: str, http: Request, response: Response):
    response.headers["Cache-Control"] = "private, no-store"
    record = require_pin(_admin_sub(http), pin_id)
    return {"pin_id": record["pin_id"], "title": record["title"], "question": record["question"],
            "chart_type": record["chart_type"], "created_at": record["analysis_at"] or record["created_at"],
            "updated_at": record["updated_at"], "legacy": record["analysis_result"] is None,
            "result": record["analysis_result"] or {"question": record["question"], "generated_sql": record["sql"],
                                                   "data": record["snapshot"] or [], "reply": ""}}


@router.post("/pins")
def create_pin(body: PinRequest, http: Request):
    owner = _admin_sub(http)
    record = require_query(owner, body.query_id)
    if not record["result"].get("generated_sql"):
        raise ai_error(AI_INPUT_INVALID)
    return {"pin_id": store.pin_query(owner, record, body.chart_type)}


@router.put("/pins/{pin_id}/result")
def update_pin(pin_id: str, body: PinRequest, http: Request):
    owner = _admin_sub(http)
    record = require_query(owner, body.query_id)
    current_pin = require_pin(owner, pin_id)
    if (current_pin["question"] or current_pin["title"]).strip() != record["question"] or not record["result"].get("generated_sql"):
        raise ai_error(AI_INPUT_INVALID)
    if not store.pin_query(owner, record, body.chart_type, pin_id):
        raise missing("PIN_NOT_FOUND", "Không tìm thấy báo cáo đã ghim.")
    return {"pin_id": pin_id}


@router.patch("/pins/{pin_id}", status_code=204)
def rename_pin(pin_id: str, body: RenameRequest, http: Request):
    if not store.rename_pin(_admin_sub(http), pin_id, body.title):
        raise missing("PIN_NOT_FOUND", "Không tìm thấy báo cáo đã ghim.")


async def current_attention(http: Request) -> dict:
    return await asyncio.to_thread(operations.attention, upstream.token_of(http), _actor(http), await _health())


@router.get("/attention")
async def attention(http: Request, response: Response):
    response.headers["Cache-Control"] = "private, no-store"
    current, actions = await asyncio.gather(current_attention(http),
                                            asyncio.to_thread(load_recent_actions, _admin_sub(http), upstream.token_of(http)))
    return {**current, "recent_actions": actions}


def load_recent_actions(owner: str, authorization: str) -> list:
    try:
        result = []
        for action in store.recent_actions(owner):
            alert_id = action["alert_id"]
            state = operations.action_status(authorization, alert_id, action["action_id"]) if action["status"] == "processing" else action
            if state:
                result.append({"alert_id": alert_id, **{key: state[key] for key in ("status", "updated_at", "outcome")}})
        return result
    except AiError:
        return []


@router.post("/attention/analyze", dependencies=[Depends(rate_limit("admin_assistant"))])
async def analyze_alerts(body: AlertsRequest, http: Request):
    current = await current_attention(http)
    selected = set(body.alert_ids)
    items = [item for item in current["items"] if item["id"] in selected]
    if any(item["type"] == "SERVICE_DOWN" for item in items):
        from app.api.endpoints.admin import get_system_logs
        operations.add_service_evidence(items, await asyncio.to_thread(get_system_logs))
    await asyncio.to_thread(operations.add_booking_evidence, upstream.token_of(http), items)
    result = await asyncio.to_thread(operations.analyze_items, items, _actor(http), body.lang)
    return {**result, "missing_ids": sorted(selected - {item["id"] for item in items}), "sources": current["sources"]}


@router.post("/actions/{action}", dependencies=[Depends(rate_limit("admin_assistant"))])
def run_action(action: Literal["stock", "issuance"], body: ConfirmActionRequest, http: Request):
    registry = {"stock": operations.execute_stock, "issuance": operations.execute_issuance}
    return registry[action](_admin_sub(http), upstream.token_of(http), body.alert_id, body.preview, str(body.request_id))


@router.get("/actions/status")
def action_status(http: Request, response: Response, alert_id: Annotated[AlertId, Query()]):
    response.headers["Cache-Control"] = "private, no-store"
    return {"receipt": operations.action_status(upstream.token_of(http), alert_id)}
