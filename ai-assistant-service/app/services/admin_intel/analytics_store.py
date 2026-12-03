"""Store query results and action receipts in the existing admin database."""
import json
from uuid import uuid4

from sqlalchemy import text

from app.core.config import settings
from app.core.errors import AiError
from app.services.admin_intel.store import _guarded, require_engine

QUERY_LIMIT = 50


@_guarded
def list_queries(owner: str) -> list[dict]:
    with require_engine().connect() as conn:
        rows = conn.execute(text("SELECT id, question, created_at FROM ai_admin_analytics_queries "
                                 "WHERE admin_sub = :owner ORDER BY created_at DESC, id DESC LIMIT :limit"),
                            {"owner": owner, "limit": QUERY_LIMIT}).mappings()
        return [dict(row) for row in rows]


@_guarded
def save_query(owner: str, question: str, result: dict) -> dict:
    params = {"owner": owner, "id": uuid4(), "question": question, "limit": QUERY_LIMIT,
              "result": json.dumps(result, ensure_ascii=False, default=str)}
    with require_engine().begin() as conn:
        conn.execute(text("SELECT pg_advisory_xact_lock(hashtext(:owner))"), {"owner": "analytics:" + owner})
        row = conn.execute(text("INSERT INTO ai_admin_analytics_queries (id, admin_sub, question, result) "
                                "VALUES (:id, :owner, :question, CAST(:result AS jsonb)) "
                                "RETURNING id, question, created_at, result"), params).mappings().one()
        conn.execute(text("DELETE FROM ai_admin_analytics_queries WHERE admin_sub = :owner AND id IN ("
                          "SELECT id FROM ai_admin_analytics_queries WHERE admin_sub = :owner "
                          "ORDER BY created_at DESC, id DESC OFFSET :limit)"), params)
    return dict(row)


@_guarded
def get_query(owner: str, query_id) -> dict | None:
    with require_engine().connect() as conn:
        row = conn.execute(text("SELECT id, question, created_at, result FROM ai_admin_analytics_queries "
                                "WHERE admin_sub = :owner AND id = :id"), {"owner": owner, "id": query_id}).mappings().first()
        return dict(row) if row else None


@_guarded
def delete_query(owner: str, query_id) -> bool:
    with require_engine().begin() as conn:
        return conn.execute(text("DELETE FROM ai_admin_analytics_queries WHERE admin_sub = :owner AND id = :id"),
                            {"owner": owner, "id": query_id}).rowcount > 0


@_guarded
def list_pins(owner: str) -> list[dict]:
    with require_engine().connect() as conn:
        rows = conn.execute(text("SELECT pin_id, title, question, sql_text AS sql, chart_type, created_at, "
                                 "COALESCE(updated_at, created_at) AS updated_at FROM ai_admin_pins "
                                 "WHERE admin_sub = :owner ORDER BY COALESCE(updated_at, created_at) DESC, pin_id"),
                            {"owner": owner}).mappings()
        return [dict(row) for row in rows]


@_guarded
def get_pin(owner: str, pin_id: str) -> dict | None:
    with require_engine().connect() as conn:
        row = conn.execute(text("SELECT pin_id, title, question, sql_text AS sql, chart_type, snapshot, created_at, "
                                "COALESCE(updated_at, created_at) AS updated_at, analysis_result, analysis_at "
                                "FROM ai_admin_pins WHERE admin_sub = :owner AND pin_id = :pin"),
                           {"owner": owner, "pin": pin_id}).mappings().first()
        return dict(row) if row else None


@_guarded
def pin_query(owner: str, query: dict, chart: str, pin_id: str | None = None) -> str | None:
    result = query["result"]
    params = {"owner": owner, "pin": pin_id or uuid4().hex, "question": query["question"],
              "title": query["question"][:200], "sql": result["generated_sql"], "chart": chart,
              "data": json.dumps(result.get("data", [])[:50], ensure_ascii=False, default=str),
              "result": json.dumps(result, ensure_ascii=False, default=str), "at": query["created_at"]}
    with require_engine().begin() as conn:
        conn.execute(text("SELECT pg_advisory_xact_lock(hashtext(:owner))"), {"owner": "pins:" + owner})
        if pin_id:
            return conn.execute(text("UPDATE ai_admin_pins SET question = :question, sql_text = :sql, chart_type = :chart, "
                                     "snapshot = CAST(:data AS jsonb), analysis_result = CAST(:result AS jsonb), "
                                     "analysis_at = :at, updated_at = now() WHERE admin_sub = :owner AND pin_id = :pin RETURNING pin_id"),
                                params).scalar()
        existing = conn.execute(text("SELECT pin_id FROM ai_admin_pins WHERE admin_sub = :owner "
                                     "AND question = :question AND sql_text = :sql ORDER BY created_at DESC LIMIT 1"), params).scalar()
        if existing:
            return existing
        count = conn.execute(text("SELECT count(*) FROM ai_admin_pins WHERE admin_sub = :owner"), params).scalar_one()
        if count >= settings.ai_pins_max_per_admin:
            raise AiError("PIN_LIMIT", 409, "Đã đạt giới hạn báo cáo có thể ghim.")
        return conn.execute(text("INSERT INTO ai_admin_pins (pin_id, admin_sub, title, question, sql_text, chart_type, "
                                 "snapshot, analysis_result, analysis_at, updated_at) "
                                 "VALUES (:pin, :owner, :title, :question, :sql, :chart, CAST(:data AS jsonb), "
                                 "CAST(:result AS jsonb), :at, now()) RETURNING pin_id"), params).scalar_one()


@_guarded
def rename_pin(owner: str, pin_id: str, title: str) -> bool:
    with require_engine().begin() as conn:
        return conn.execute(text("UPDATE ai_admin_pins SET title = :title, updated_at = now() "
                                 "WHERE admin_sub = :owner AND pin_id = :pin"),
                            {"owner": owner, "pin": pin_id, "title": title}).rowcount > 0


@_guarded
def claim_action(action_id: str, owner: str, alert_id: str, preview: dict) -> bool:
    with require_engine().begin() as conn:
        return conn.execute(text("INSERT INTO ai_admin_analytics_actions (action_id, admin_sub, alert_id, preview, status) "
                                 "VALUES (:id, :owner, :alert, CAST(:preview AS jsonb), 'processing') ON CONFLICT DO NOTHING"),
                            {"id": action_id, "owner": owner, "alert": alert_id, "preview": json.dumps(preview)}).rowcount > 0


@_guarded
def action_receipt(alert_id: str, action_id: str | None = None) -> dict | None:
    with require_engine().connect() as conn:
        row = conn.execute(text("SELECT action_id, status, outcome, updated_at FROM ai_admin_analytics_actions "
                                "WHERE alert_id = :alert AND (CAST(:id AS text) IS NULL OR action_id = :id) "
                                "ORDER BY created_at DESC LIMIT 1"), {"alert": alert_id, "id": action_id}).mappings().first()
        return dict(row) if row else None


@_guarded
def recent_actions(owner: str) -> list[dict]:
    with require_engine().connect() as conn:
        rows = conn.execute(text("SELECT action_id, alert_id, status, outcome, updated_at FROM ai_admin_analytics_actions "
                                 "WHERE admin_sub = :owner ORDER BY updated_at DESC LIMIT 5"),
                            {"owner": owner}).mappings()
        return [dict(row) for row in rows]


@_guarded
def finish_action(action_id: str, status: str, outcome: dict) -> dict:
    with require_engine().begin() as conn:
        row = conn.execute(text("UPDATE ai_admin_analytics_actions SET status = :status, outcome = CAST(:outcome AS jsonb), "
                                "updated_at = now() WHERE action_id = :id AND status = 'processing' "
                                "RETURNING status, outcome, updated_at"),
                           {"id": action_id, "status": status, "outcome": json.dumps(outcome)}).mappings().first()
        if row is None:
            row = conn.execute(text("SELECT status, outcome, updated_at FROM ai_admin_analytics_actions "
                                    "WHERE action_id = :id"), {"id": action_id}).mappings().one()
    return dict(row)
