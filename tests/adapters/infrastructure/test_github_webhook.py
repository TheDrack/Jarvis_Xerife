import hashlib
import hmac
import json

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from app.adapters.infrastructure.routers.github_webhook import (
    create_github_webhook_router,
    map_github_comment_to_message,
    verify_github_signature,
)

SECRET = "test-secret"
OWNER = "owner-1"


def _pr_comment_payload(login="TheDrack", body="Revisem a Fase 3.", action="created"):
    return {
        "action": action,
        "comment": {
            "id": 123,
            "body": body,
            "html_url": "https://github.com/TheDrack/Jarvis_Xerife/pull/903#issuecomment-123",
            "user": {"login": login, "type": "User"},
        },
        "issue": {
            "number": 903,
            "pull_request": {"url": "https://api.github.com/repos/TheDrack/Jarvis_Xerife/pulls/903"},
        },
        "repository": {"full_name": "TheDrack/Jarvis_Xerife"},
    }


def _issue_comment_payload(login="TheDrack", body="Dúvida sobre o ledger."):
    payload = _pr_comment_payload(login=login, body=body)
    del payload["issue"]["pull_request"]
    return payload


def _review_comment_payload(login="TheDrack"):
    return {
        "action": "created",
        "comment": {
            "id": 456,
            "body": "Aqui o cursor precisa de teste.",
            "html_url": "https://github.com/TheDrack/Jarvis_Xerife/pull/903#discussion_r456",
            "user": {"login": login, "type": "User"},
        },
        "pull_request": {"number": 903},
        "repository": {"full_name": "TheDrack/Jarvis_Xerife"},
    }


def _signed_headers_for(body: bytes, event: str, delivery: str) -> dict[str, str]:
    signature = hmac.new(SECRET.encode(), body, hashlib.sha256).hexdigest()
    return {
        "X-Hub-Signature-256": f"sha256={signature}",
        "X-GitHub-Event": event,
        "X-GitHub-Delivery": delivery,
        "Content-Type": "application/json",
    }


class FakeLedger:
    """In-memory stand-in for AgentMessageService.publish_message."""

    def __init__(self):
        self.published: list[dict] = []

    def publish(self, **kwargs):
        row = {"message_id": f"msg-{len(self.published) + 1}", **kwargs}
        self.published.append(row)
        return row


@pytest.fixture
def ledger_client(monkeypatch):
    monkeypatch.setenv("GITHUB_WEBHOOK_SECRET", SECRET)
    monkeypatch.delenv("JARVIS_TASK_QUEUE_DATABASE_URL", raising=False)
    monkeypatch.delenv("DATABASE_URL", raising=False)
    ledger = FakeLedger()
    app = FastAPI()
    app.include_router(
        create_github_webhook_router(
            ledger_publish=ledger.publish, ledger_owner_id=OWNER
        )
    )
    return TestClient(app), ledger


def test_map_pr_issue_comment_is_review_from_github_sender():
    mapped = map_github_comment_to_message(
        "issue_comment", _pr_comment_payload(), "delivery-1"
    )
    assert mapped is not None
    assert mapped["sender_agent"] == "github:TheDrack"
    assert mapped["message_type"] == "REVIEW"
    assert mapped["recipient_agent"] is None
    assert mapped["correlation_id"] == "github:pr:TheDrack/Jarvis_Xerife#903"
    assert mapped["idempotency_key"] == "github-webhook:delivery-1"
    assert "Revisem a Fase 3." in mapped["content"]
    assert mapped["evidence"]["comment_url"].endswith("#issuecomment-123")


def test_map_plain_issue_comment_is_question():
    mapped = map_github_comment_to_message(
        "issue_comment", _issue_comment_payload(), "delivery-2"
    )
    assert mapped is not None
    assert mapped["message_type"] == "QUESTION"
    assert mapped["correlation_id"] == "github:issue:TheDrack/Jarvis_Xerife#903"


def test_map_review_comment_is_review():
    mapped = map_github_comment_to_message(
        "pull_request_review_comment", _review_comment_payload(), "delivery-3"
    )
    assert mapped is not None
    assert mapped["message_type"] == "REVIEW"
    assert mapped["correlation_id"] == "github:pr:TheDrack/Jarvis_Xerife#903"


def test_map_never_impersonates_worker_agent():
    mapped = map_github_comment_to_message(
        "issue_comment", _pr_comment_payload(login="chatgpt"), "delivery-4"
    )
    assert mapped is not None
    assert mapped["sender_agent"] == "github:chatgpt"
    assert mapped["sender_agent"] not in ("muse", "chatgpt")


def test_map_ignores_other_events_edited_and_bots_and_empty_body():
    assert (
        map_github_comment_to_message("push", {"action": "created"}, "d-1") is None
    )
    assert (
        map_github_comment_to_message(
            "issue_comment", _pr_comment_payload(action="edited"), "d-2"
        )
        is None
    )
    assert (
        map_github_comment_to_message(
            "issue_comment", _pr_comment_payload(body="  "), "d-3"
        )
        is None
    )
    bot_payload = _pr_comment_payload()
    bot_payload["comment"]["user"] = {"login": "github-actions[bot]", "type": "Bot"}
    assert map_github_comment_to_message("issue_comment", bot_payload, "d-4") is None


def test_map_truncates_oversized_body_to_ledger_limit():
    mapped = map_github_comment_to_message(
        "issue_comment", _pr_comment_payload(body="x" * 20000), "d-5"
    )
    assert mapped is not None
    assert len(mapped["content"]) <= 16000
    assert mapped["content"].endswith("… [truncado]")


def test_webhook_publishes_pr_comment_to_ledger(ledger_client):
    client, ledger = ledger_client
    body = json.dumps(_pr_comment_payload()).encode()
    response = client.post(
        "/v1/github/webhook",
        content=body,
        headers=_signed_headers_for(body, "issue_comment", "delivery-10"),
    )
    assert response.status_code == 200, response.text
    assert response.json()["ledger"] == "published"
    assert response.json()["message_id"] == "msg-1"
    assert len(ledger.published) == 1
    assert ledger.published[0]["sender_agent"] == "github:TheDrack"
    assert ledger.published[0]["owner_id"] == OWNER
    assert ledger.published[0]["created_by"] == "github-webhook"


def test_webhook_ignores_irrelevant_event_without_publishing(ledger_client):
    client, ledger = ledger_client
    body = json.dumps({"action": "opened"}).encode()
    response = client.post(
        "/v1/github/webhook",
        content=body,
        headers=_signed_headers_for(body, "pull_request", "delivery-11"),
    )
    assert response.status_code == 200, response.text
    assert response.json()["ledger"] == "ignored"
    assert ledger.published == []


def test_webhook_without_ledger_config_returns_503_for_mappable_event(monkeypatch):
    monkeypatch.setenv("GITHUB_WEBHOOK_SECRET", SECRET)
    monkeypatch.delenv("JARVIS_TASK_QUEUE_DATABASE_URL", raising=False)
    monkeypatch.delenv("DATABASE_URL", raising=False)
    monkeypatch.delenv("JARVIS_LEDGER_WORKER_OWNER_ID", raising=False)
    app = FastAPI()
    app.include_router(create_github_webhook_router())
    body = json.dumps(_pr_comment_payload()).encode()
    response = TestClient(app).post(
        "/v1/github/webhook",
        content=body,
        headers=_signed_headers_for(body, "issue_comment", "delivery-12"),
    )
    assert response.status_code == 503


def test_webhook_ignored_event_does_not_need_ledger(monkeypatch):
    monkeypatch.setenv("GITHUB_WEBHOOK_SECRET", SECRET)
    monkeypatch.delenv("JARVIS_TASK_QUEUE_DATABASE_URL", raising=False)
    monkeypatch.delenv("DATABASE_URL", raising=False)
    monkeypatch.delenv("JARVIS_LEDGER_WORKER_OWNER_ID", raising=False)
    app = FastAPI()
    app.include_router(create_github_webhook_router())
    body = json.dumps({"action": "opened"}).encode()
    response = TestClient(app).post(
        "/v1/github/webhook",
        content=body,
        headers=_signed_headers_for(body, "push", "delivery-13"),
    )
    assert response.status_code == 200
    assert response.json()["ledger"] == "ignored"


def signed_headers(body: bytes, delivery: str = "delivery-1") -> dict[str, str]:
    signature = hmac.new(SECRET.encode(), body, hashlib.sha256).hexdigest()
    return {
        "X-Hub-Signature-256": f"sha256={signature}",
        "X-GitHub-Event": "workflow_run",
        "X-GitHub-Delivery": delivery,
        "Content-Type": "application/json",
    }


@pytest.fixture
def client(monkeypatch):
    monkeypatch.setenv("GITHUB_WEBHOOK_SECRET", SECRET)
    app = FastAPI()
    app.include_router(create_github_webhook_router())
    return TestClient(app)


def test_verify_signature_accepts_valid_hmac():
    body = b'{"action":"completed"}'
    signature = "sha256=" + hmac.new(SECRET.encode(), body, hashlib.sha256).hexdigest()
    assert verify_github_signature(SECRET, body, signature)


def test_verify_signature_rejects_wrong_signature():
    assert not verify_github_signature(SECRET, b"{}", "sha256=" + "0" * 64)


def test_missing_secret_returns_service_unavailable(monkeypatch):
    monkeypatch.delenv("GITHUB_WEBHOOK_SECRET", raising=False)
    app = FastAPI()
    app.include_router(create_github_webhook_router())
    response = TestClient(app).post(
        "/v1/github/webhook",
        content=b"{}",
        headers={"X-GitHub-Event": "push", "X-GitHub-Delivery": "x"},
    )
    assert response.status_code == 503


def test_missing_required_headers_returns_400(client):
    assert client.post("/v1/github/webhook", content=b"{}").status_code == 400


def test_invalid_signature_returns_401(client):
    response = client.post(
        "/v1/github/webhook",
        content=b"{}",
        headers={
            "X-Hub-Signature-256": "sha256=" + "0" * 64,
            "X-GitHub-Event": "push",
            "X-GitHub-Delivery": "bad-signature",
        },
    )
    assert response.status_code == 401


def test_valid_delivery_is_accepted_and_duplicate_is_idempotent(client):
    body = json.dumps({"action": "completed"}).encode()
    headers = signed_headers(body)
    first = client.post("/v1/github/webhook", content=body, headers=headers)
    second = client.post("/v1/github/webhook", content=body, headers=headers)
    assert first.status_code == 200
    assert first.json()["ok"] is True
    assert second.status_code == 200
    assert second.json()["duplicate"] is True


def test_invalid_json_returns_400(client):
    body = b"{"
    response = client.post(
        "/v1/github/webhook", content=body, headers=signed_headers(body)
    )
    assert response.status_code == 400
