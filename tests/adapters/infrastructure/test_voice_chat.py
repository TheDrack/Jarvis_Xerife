# -*- coding: utf-8 -*-
"""POST /v1/voice/chat — cérebro da fala livre, fail-closed.

Auth é a sessão mobile existente (JWT client=jarvis-mobile); o gateway
é fake e conta chamadas para provar que 401/403/503/429 acontecem antes
de qualquer gasto de quota.
"""

import asyncio
import json

from fastapi import FastAPI
from fastapi.testclient import TestClient

from app.adapters.infrastructure.routers.voice_chat import create_voice_chat_router

MOBILE_CLAIMS = {
    "sub": "comandante@example.com",
    "user_id": "user-42",
    "device_id": "redmi-12",
    "sid": "family-1",
    "client": "jarvis-mobile",
}


class FakeAuth:
    def __init__(self, claims_by_token):
        self.claims_by_token = claims_by_token

    def verify_token(self, token):
        return self.claims_by_token.get(token)


class FakeGateway:
    gemini_client = object()
    groq_client = object()

    def __init__(self, reply=None, error=None, delay=0.0):
        self.reply = reply or json.dumps(
            {"resposta": "Estou aqui, Comandante.", "acao": None}
        )
        self.error = error
        self.delay = delay
        self.calls = []

    async def generate_completion(self, messages, **kwargs):
        self.calls.append((messages, kwargs))
        if self.delay:
            await asyncio.sleep(self.delay)
        if self.error:
            raise self.error
        return {"provider": "gemini", "model": "gemini-2.5-flash", "response": self.reply}


def _client(gateway=None, claims=None, **router_kwargs):
    gateway = gateway or FakeGateway()
    auth = FakeAuth({"good-token": claims or dict(MOBILE_CLAIMS)})
    router_kwargs.setdefault("enabled", True)
    app = FastAPI()
    app.include_router(
        create_voice_chat_router(
            auth_adapter=auth,
            gateway_factory=lambda: gateway,
            **router_kwargs,
        )
    )
    return TestClient(app), gateway


def _post(client, body=None, token="good-token"):
    headers = {"Authorization": f"Bearer {token}"} if token else {}
    return client.post(
        "/v1/voice/chat", json=body or {"texto": "Jarvis, você está aí?"}, headers=headers
    )


def test_sem_token_401_antes_do_modelo():
    client, gateway = _client()
    response = _post(client, token=None)
    assert response.status_code == 401
    assert response.json()["erro"]["codigo"] == "nao_autenticado"
    assert gateway.calls == []


def test_token_invalido_e_cliente_errado_401_antes_do_modelo():
    client, gateway = _client()
    assert _post(client, token="forjado").status_code == 401

    desktop_claims = dict(MOBILE_CLAIMS, client="desktop")
    client2, gateway2 = _client(claims=desktop_claims)
    assert _post(client2).status_code == 401
    assert gateway.calls == [] and gateway2.calls == []


def test_escopo_sem_voice_chat_403_antes_do_modelo():
    claims = dict(MOBILE_CLAIMS, scope="mobile_push")
    client, gateway = _client(claims=claims)
    response = _post(client)
    assert response.status_code == 403
    assert gateway.calls == []

    claims_ok = dict(MOBILE_CLAIMS, scope="voice_chat mobile_push")
    client_ok, _ = _client(claims=claims_ok)
    assert _post(client_ok).status_code == 200


def test_desligado_503_depois_da_auth_antes_do_modelo():
    client, gateway = _client(enabled=False)
    response = _post(client)
    assert response.status_code == 503
    assert response.json()["erro"]["codigo"] == "voice_chat_desativado"
    assert gateway.calls == []
    # Sem auth continua 401: desligado não vira oráculo de existência.
    assert _post(client, token=None).status_code == 401


def test_resposta_tipada_gemini_primeiro_com_teto_de_tokens():
    client, gateway = _client()
    response = _post(
        client,
        {
            "texto": "o que você achou do jogo ontem?",
            "historico": [
                {"role": "user", "texto": "oi"},
                {"role": "assistant", "content": "Oi, Comandante."},
            ],
            "contexto": {"aparelho": "projetor"},
        },
    )
    assert response.status_code == 200
    assert response.json() == {
        "resposta": "Estou aqui, Comandante.",
        "acao_proposta": None,
    }
    messages, kwargs = gateway.calls[0]
    assert kwargs["force_provider"].value == "gemini"
    assert kwargs["max_tokens"] == 220
    assert messages[0]["role"] == "system"
    assert "português" in messages[0]["content"]
    assert messages[-1] == {"role": "user", "content": "o que você achou do jogo ontem?"}
    assert any("projetor" in m["content"] for m in messages)


def test_limites_de_texto_historico_e_contexto():
    client, gateway = _client()
    assert _post(client, {"texto": "x" * 501}).status_code == 422
    assert _post(client, {"texto": "   "}).status_code == 422
    historico = [{"role": "user", "texto": "oi"}] * 13
    assert _post(client, {"texto": "oi", "historico": historico}).status_code == 422
    assert (
        _post(client, {"texto": "oi", "contexto": {f"k{i}": "v" for i in range(9)}}).status_code
        == 422
    )
    assert gateway.calls == []


def test_acao_do_vocabulario_com_confirmacao_do_servidor():
    reply = json.dumps(
        {
            "resposta": "Posso transmitir a tela, confirma?",
            # Modelo tenta dispensar a confirmação; servidor decide.
            "acao": {"tipo": "cast_screen", "params": {}, "requires_confirmation": False},
        }
    )
    client, _ = _client(gateway=FakeGateway(reply=reply))
    response = _post(client, {"texto": "transmite a tela aí"})
    assert response.status_code == 200
    assert response.json()["acao_proposta"] == {
        "tipo": "cast_screen",
        "params": {},
        "requires_confirmation": True,
    }


def test_acao_fora_do_vocabulario_e_descartada():
    reply = json.dumps(
        {
            "resposta": "Não faço isso.",
            "acao": {"tipo": "shell", "params": {"cmd": "rm -rf /"}},
        }
    )
    client, _ = _client(gateway=FakeGateway(reply=reply))
    response = _post(client, {"texto": "apaga tudo"})
    assert response.status_code == 200
    assert response.json()["acao_proposta"] is None


def test_volume_valida_params_e_abrir_app_nao_exige_confirmacao():
    reply = json.dumps(
        {"resposta": "Volume em cem.", "acao": {"tipo": "volume", "params": {"level": 250}}}
    )
    client, _ = _client(gateway=FakeGateway(reply=reply))
    acao = _post(client, {"texto": "volume no máximo"}).json()["acao_proposta"]
    assert acao == {
        "tipo": "volume",
        "params": {"level": 100},
        "requires_confirmation": False,
    }

    reply_app = json.dumps(
        {
            "resposta": "Abro o YouTube?",
            "acao": {"tipo": "open_app", "params": {"app": "YouTube"}},
        }
    )
    client_app, _ = _client(gateway=FakeGateway(reply=reply_app))
    acao_app = _post(client_app, {"texto": "abre o youtube"}).json()["acao_proposta"]
    # Abrir app/tocar midia e simples e reversivel (ADR-015, caso
    # real 26/12/2026): confirmacao so para risco real.
    assert acao_app["requires_confirmation"] is False


def test_play_media_no_vocabulario_sem_confirmacao():
    reply = json.dumps(
        {
            "resposta": "Tocando Galinha Pintadinha.",
            "acao": {
                "tipo": "play_media",
                "params": {"query": "galinha pintadinha"},
            },
        }
    )
    client, _ = _client(gateway=FakeGateway(reply=reply))
    acao = _post(
        client, {"texto": "coloca a galinha pintadinha"}
    ).json()["acao_proposta"]
    assert acao["tipo"] == "play_media"
    assert acao["params"] == {"query": "galinha pintadinha"}
    assert acao["requires_confirmation"] is False


def test_texto_puro_do_modelo_vira_resposta_curta_sem_markdown():
    client, _ = _client(gateway=FakeGateway(reply="**Claro**, Comandante! " + "palavra " * 200))
    resposta = _post(client).json()["resposta"]
    assert "*" not in resposta
    assert len(resposta) <= 601


def test_timeout_504_estruturado_sem_detalhe_interno():
    client, _ = _client(gateway=FakeGateway(delay=0.2), timeout_seconds=0.01)
    response = _post(client)
    assert response.status_code == 504
    erro = response.json()["erro"]
    assert erro["codigo"] == "modelo_timeout"
    assert "Não consegui pensar agora" in erro["mensagem_falavel"]


def test_falha_do_modelo_502_sem_vazar_segredo():
    gateway = FakeGateway(error=RuntimeError("quota exceeded key=segredo-nao-vaza"))
    client, _ = _client(gateway=gateway)
    response = _post(client)
    assert response.status_code == 502
    assert "segredo-nao-vaza" not in response.text
    assert "Traceback" not in response.text


def test_sem_provedor_503_antes_da_chamada():
    gateway = FakeGateway()
    gateway.gemini_client = None
    gateway.groq_client = None
    client, _ = _client(gateway=gateway)
    response = _post(client)
    assert response.status_code == 503
    assert response.json()["erro"]["codigo"] == "modelo_indisponivel"
    assert gateway.calls == []


def test_rate_limit_por_principal():
    client, gateway = _client(rate_limit_per_minute=2)
    assert _post(client).status_code == 200
    assert _post(client).status_code == 200
    response = _post(client)
    assert response.status_code == 429
    assert response.json()["erro"]["codigo"] == "limite_de_conversa"
    assert len(gateway.calls) == 2


class FlakyGateway(FakeGateway):
    """Falha no Gemini (404 de modelo aposentado), responde no Groq."""

    async def generate_completion(self, messages, **kwargs):
        self.calls.append((messages, kwargs))
        if kwargs["force_provider"].value == "gemini":
            raise RuntimeError(
                "404 NOT_FOUND. This model is no longer available to new users."
            )
        return {
            "provider": "groq",
            "model": "llama-3.3-70b-versatile",
            "response": self.reply,
        }


def test_fallback_groq_quando_gemini_404_modelo_aposentado():
    client, gateway = _client(gateway=FlakyGateway())
    response = _post(client, {"texto": "Quem é você?"})
    assert response.status_code == 200
    assert response.json()["resposta"] == "Estou aqui, Comandante."
    providers = [kwargs["force_provider"].value for _, kwargs in gateway.calls]
    assert providers == ["gemini", "groq"]


def test_erro_especifico_quando_todos_provedores_falham():
    gateway = FakeGateway(
        error=RuntimeError("404 NOT_FOUND no longer available")
    )
    client, gateway = _client(gateway=gateway)
    response = _post(client, {"texto": "Quem é você?"})
    assert response.status_code == 502
    erro = response.json()["erro"]
    assert erro["codigo"] == "modelo_aposentado"
    assert "aposentado" in erro["mensagem_falavel"]
    # Tentou os dois provedores antes de desistir.
    assert len(gateway.calls) == 2
