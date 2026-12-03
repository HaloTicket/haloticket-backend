from datetime import datetime, timezone
from types import SimpleNamespace

from test_admin_ai_routes import _token, api

from app.services.admin_intel import analytics_operations as ops, risk_service
from app.services.ai import analysis_service


def test_workspace_schema_is_admin_only(api, monkeypatch):
    class Engine:
        def schema_description(self):
            return 'v_events: id, title'

    monkeypatch.setattr(analysis_service, 'engine_for', lambda profile: Engine())
    assert api.get('/api/admin/analytics/schema').json() == {'schema': 'v_events: id, title'}
    response = api.get('/api/admin/analytics/schema', headers={'Authorization': 'Bearer ' + _token(('ROLE_USER',))})
    assert response.status_code == 403


def test_workspace_rejects_blank_question(api):
    assert api.post('/api/admin/analytics/queries', json={'question': '   '}).status_code == 422


def test_action_requires_explicit_confirmation(api):
    response = api.post('/api/admin/analytics/actions/stock', json={
        'alert_id': 'STOCK_DISCREPANCY:one',
        'preview': 'a' * 64,
        'request_id': '12074a76-f33c-4ed0-a4d2-2f9b9ca513c0',
        'confirmed': False,
    })
    assert response.status_code == 422


def test_stock_only_reports_success_after_recheck(monkeypatch):
    row = {"ticketTypeId": "one", "initial": 10, "remaining": 9, "held": 2, "heldByReservations": 2, "issued": 3}
    alert = {"type": "STOCK_DISCREPANCY", "id": "STOCK_DISCREPANCY:one", "evidence": row}
    preview = ops.stock_preview(alert)
    sources = iter([row, row])
    monkeypatch.setattr(ops, "read_stock_state", lambda token, ref: next(sources))
    monkeypatch.setattr(ops.analytics_store, "action_receipt", lambda *args: None)
    monkeypatch.setattr(ops.analytics_store, "claim_action", lambda *args: True)
    monkeypatch.setattr(ops.analytics_store, "finish_action", lambda key, status, outcome: {"status": status, "outcome": outcome})

    def fix(url, **kwargs):
        assert kwargs["params"] == {"initial": 10, "remaining": 9, "held": 2, "issued": 3}
        return SimpleNamespace(status_code=200, json=lambda: {"ticketTypeId": "one", "remaining": 7, "diffStockVsIssued": 0})

    monkeypatch.setattr(ops.httpx, "post", fix)
    result = ops.execute_stock("admin", "token", alert["id"], preview["token"], "request-id")
    assert result["status"] == "manual"
    assert result["outcome"]["reason"] == "STOCK_NOT_VERIFIED"


def test_async_issuance_stays_processing_until_booking_service_verifies(monkeypatch):
    alert = "PAID_WITHOUT_TICKETS:booking-one"
    receipt = {"action_id": "one", "status": "processing", "updated_at": datetime.now(timezone.utc)}
    checked = {"paid": True, "expectedTickets": 3, "issuedTickets": 2}
    monkeypatch.setattr(ops.analytics_store, "action_receipt", lambda *args: receipt)
    monkeypatch.setattr(ops.analytics_store, "finish_action", lambda key, status, outcome: {**receipt, "status": status, "outcome": outcome})
    monkeypatch.setattr(ops, "verified_issuance", lambda *args: checked)
    assert ops.action_status("token", alert)["status"] == "processing"
    checked["issuedTickets"] = 3
    assert ops.action_status("token", alert)["status"] == "resolved"


def test_workspace_risk_uses_rules_without_reusing_model_generated_assessments(monkeypatch):
    event = {"id": "e1", "title": "An event"}

    def compute(selected, built, authorization, ai_state, flags, metadata):
        assert selected is event
        assert ai_state == "skipped"
        assert not flags
        return {"risk_level": "MEDIUM"}

    def load_assessment(*args, **kwargs):
        raise AssertionError("A saved assessment can contain semantic AI output")

    monkeypatch.setattr(risk_service, "_compute", compute)
    monkeypatch.setattr(risk_service, "assess", load_assessment)
    assert risk_service.ensure_assessments("token", "admin", [event], rules_only=True) == {"e1": {"risk_level": "MEDIUM"}}
