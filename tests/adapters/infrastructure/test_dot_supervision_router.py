# -*- coding: utf-8 -*-
"""Supervisão do DOT: registro no ledger, correção de volta, sinal.

Serviço do ledger é fake em memória com a mesma semântica de
idempotência; auth é a sessão mobile existente.
"""
import logging

from fastapi import FastAPI
from fastapi.testclient import TestClient

from app.adapters.infrastructure.routers.dot_supervision import (
    create_dot_supervision_router,
)

MOBILE_CLAIMS = {
    "sub": "comandante@example.com",
    "user_id": "user-42",
    "device_id": "redmi-12",
    "sid": "family-1",
    "client": "jarvis-mobile",
}


class FakeAuth:
    def verify_token(self, token):
        return dict(MOBILE_CLAIMS) if token == "good-token" else None


class FakeLedger:
    def __init__(self):
        self.rows = []
        self.by_idempotency = {}

    def publish_message(self, sender, message_type, content, **kwargs):
        key = kwargs.get("idempotency_key")
        if key in self.by_idempotency:
            return self.by_idempotency[key]
        row = {
            "message_id": f"msg-{len(self.rows) + 1}",
            "sender_agent": sender,
            "recipient_agent": kwargs.get("recipient_agent"),
            "message_type": message_type,
            "content": content,
            "evidence": kwargs.get("evidence") or {},
            "correlation_id": kwargs.get("correlation_id"),
            "created_at": "2026-12-29T20:43:00+00:00",
        }
        self.rows.append(row)
        if key:
            self.by_idempotency[key] = row
        return row

    def list_messages(self, **kwargs):
        rows = self.rows
        if kwargs.get("correlation_id"):
            rows = [r for r in rows if r["correlation_id"] == kwargs["correlation_id"]]
        if kwargs.get("sender_agent"):
            rows = [r for r in rows if r["sender_agent"] == kwargs["sender_agent"]]
        if kwargs.get("message_type"):
            rows = [r for r in rows if r["message_type"] == kwargs["message_type"]]
        return rows[-kwargs.get("limit", 50):]


def _client(ledger=None, **kwargs):
    ledger = ledger or FakeLedger()
    kwargs.setdefault("enabled", True)
    app = FastAPI()
    app.include_router(
        create_dot_supervision_router(
            auth_adapter=FakeAuth(),
            service_factory=lambda: ledger,
            **kwargs,
        )
    )
    return TestClient(app), ledger


def _body(**over):
    base = {
        "client_record_id": "rec-12345678",
        "heard": "coloca desenho e abaixa o volume",
        "understood": "mídia via agente + volume local",
        "answered": "Sem conexão com o Jarvis.",
        "agent": "cerebro-voz",
        "outcome": "falhou",
        "latency_ms": 8100,
    }
    base.update(over)
    return base


HEADERS = {"Authorization": "Bearer good-token"}


def test_sem_token_401_e_nada_publicado():
    client, ledger = _client()
    response = client.post("/v1/dot/supervision/records", json=_body())
    assert response.status_code == 401
    assert ledger.rows == []


def test_desativado_503():
    client, ledger = _client(enabled=False)
    response = client.post("/v1/dot/supervision/records", json=_body(), headers=HEADERS)
    assert response.status_code == 503
    assert ledger.rows == []


def test_registro_publica_task_idempotente_com_veredito():
    client, ledger = _client()
    first = client.post("/v1/dot/supervision/records", json=_body(), headers=HEADERS)
    assert first.status_code == 200
    payload = first.json()
    assert payload["correlation_id"] == "dot-supervision-rec-12345678"
    assert payload["verdict"]["status"] == "needs_correction"
    assert "agente_falhou" in payload["verdict"]["flags"]
    assert len(ledger.rows) == 1
    row = ledger.rows[0]
    assert row["sender_agent"] == "dot-mobile"
    assert row["recipient_agent"] == "muse"
    assert row["message_type"] == "TASK"
    # Reenvio do mesmo registro não duplica.
    again = client.post("/v1/dot/supervision/records", json=_body(), headers=HEADERS)
    assert again.status_code == 200
    assert len(ledger.rows) == 1


def test_segredo_redigido_no_servidor():
    client, ledger = _client()
    client.post(
        "/v1/dot/supervision/records",
        json=_body(heard="minha senha é abc123456"),
        headers=HEADERS,
    )
    assert "abc123456" not in ledger.rows[0]["content"]
    assert "abc123456" not in str(ledger.rows[0]["evidence"])


def test_correcao_result_volta_para_o_celular():
    client, ledger = _client()
    client.post("/v1/dot/supervision/records", json=_body(), headers=HEADERS)
    pending = client.get("/v1/dot/supervision/records/rec-12345678", headers=HEADERS)
    assert pending.json()["status"] == "pending"
    ledger.publish_message(
        "muse",
        "RESULT",
        "Correção: era timeout, não falta de conexão.",
        recipient_agent="dot-mobile",
        evidence={"speak_text": "Comandante, era lentidão do cérebro, já corrigi."},
        correlation_id="dot-supervision-rec-12345678",
        idempotency_key="dot-supervision-rec-12345678-result",
    )
    corrected = client.get("/v1/dot/supervision/records/rec-12345678", headers=HEADERS)
    assert corrected.json()["status"] == "corrected"
    assert "lentidão" in corrected.json()["speak_text"]


def test_sinal_publico_sem_conteudo():
    client, ledger = _client()
    client.post("/v1/dot/supervision/records", json=_body(), headers=HEADERS)
    signal = client.get("/v1/dot/supervision/signal")
    assert signal.status_code == 200
    payload = signal.json()
    assert payload["count"] == 1
    assert payload["latest_at"]
    assert payload["latest_hash"]
    assert "desenho" not in str(payload)


def test_publish_ok_loga_veredito_sem_conteudo(caplog):
    client, _ledger = _client()
    with caplog.at_level(logging.INFO, logger="app.adapters.infrastructure.routers.dot_supervision"):
        response = client.post(
            "/v1/dot/supervision/records", json=_body(), headers=HEADERS
        )
    assert response.status_code == 200
    assert "dot_supervision publish ok" in caplog.text
    assert "veredito=needs_correction" in caplog.text
    # Diagnóstico sem vazar conversa: texto do registro fora do log.
    assert "desenho" not in caplog.text
    assert "Sem conexão" not in caplog.text


class _BrokenLedger(FakeLedger):
    def publish_message(self, *args, **kwargs):
        raise RuntimeError("boom com desenho dentro")


def test_publish_falha_loga_classe_sem_conteudo(caplog):
    client, _ledger = _client(ledger=_BrokenLedger())
    with caplog.at_level(logging.WARNING, logger="app.adapters.infrastructure.routers.dot_supervision"):
        response = client.post(
            "/v1/dot/supervision/records", json=_body(), headers=HEADERS
        )
    assert response.status_code == 503
    assert "dot_supervision publish falhou" in caplog.text
    assert "classe=RuntimeError" in caplog.text
    assert "desenho" not in caplog.text
    assert "boom" not in caplog.text
