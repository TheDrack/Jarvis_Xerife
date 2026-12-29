# -*- coding: utf-8 -*-
"""Pytest configuration and fixtures"""

import os
import re
import sys
from unittest.mock import MagicMock

import pytest

# Mock hardware-related modules for testing without hardware/display
# This must happen before any imports of modules that depend on these
sys.modules["pyautogui"] = MagicMock()
sys.modules["pynput"] = MagicMock()
sys.modules["pynput.keyboard"] = MagicMock()
sys.modules["speech_recognition"] = MagicMock()
sys.modules["pyttsx3"] = MagicMock()
sys.modules["pyperclip"] = MagicMock()

# Mock Google Generative AI for testing without API key
sys.modules["google"] = MagicMock()
sys.modules["google.genai"] = MagicMock()
sys.modules["google.genai.types"] = MagicMock()
sys.modules["google.ai"] = MagicMock()
sys.modules["google.ai.generativelanguage"] = MagicMock()

# Legacy modules removed from the current codebase.
# Keep the old fixtures loadable so that tests importing the conftest
# do not fail at collection time. They fall back to a controlled mock when
# the legacy implementation is not present.
sys.modules.setdefault("app.core.engine", MagicMock())
sys.modules.setdefault("app.actions.system_commands", MagicMock())


@pytest.fixture(autouse=True)
def _restore_default_event_loop():
    """Garante um event loop padrão utilizável para testes síncronos.

    ``asyncio_mode = auto`` faz o pytest-asyncio encerrar o loop após cada
    teste assíncrono, deixando a policy sem loop na thread principal. Testes
    síncronos que usam ``asyncio.get_event_loop()`` então quebram com
    ``RuntimeError: There is no current event loop`` — dependendo apenas da
    ordem de execução (o mesmo teste passa isolado e falha na suíte completa).

    Recriamos um loop padrão no teardown quando a policy ficou sem loop aberto.
    """
    yield

    import asyncio

    policy = asyncio.get_event_loop_policy()
    try:
        loop = policy.get_event_loop()
        if loop.is_closed():
            raise RuntimeError("event loop closed")
    except Exception:
        try:
            policy.set_event_loop(policy.new_event_loop())
        except Exception:
            pass


@pytest.fixture(autouse=True)
def _pin_da_ancora_isolado(tmp_path, monkeypatch):
    """A suíte não pode depender do pin real commitado no repositório.

    Com o enrollment, `config/session_anchor_pin.json` existe na árvore e
    todo gateway sem `anchor_pin_path` explícito passaria a exigir grant
    assinado — os testes legados de sessão quebrariam pelo estado do repo,
    não pelo comportamento sob teste. Apontamos o pin padrão para um caminho
    inexistente em tmp; testes da âncora passam o caminho explicitamente.
    """
    monkeypatch.setenv(
        "JARVIS_SESSION_ANCHOR_PIN", str(tmp_path / "no-anchor-pin.json")
    )


@pytest.fixture(autouse=True)
def _ambiente_sem_chaves_de_api(monkeypatch):
    """Os testes não podem depender de chaves reais do ambiente.

    No CI, os secrets (GROQ_API_KEY, GEMINI_API_KEY...) são injetados no passo de
    testes. Sem esta limpeza, testes que assumem "sem chave" passam localmente e
    falham no CI. Aqui cada teste começa sem chaves, como numa máquina limpa.
    """
    for var in (
        "GROQ_API_KEY", "GEMINI_API_KEY", "GOOGLE_API_KEY", "OPENROUTER_API_KEY",
        "MISTRAL_API_KEY", "OPENAI_API_KEY", "ANTHROPIC_API_KEY",
    ):
        monkeypatch.delenv(var, raising=False)


_BRACKETED_IPV6_RE = re.compile(r"^\[([0-9A-Fa-f:]+)\](?::(\d+))?$")


def _normalizar_no_proxy(valor):
    """Reescreve entradas IPv6 entre colchetes para a forma nua.

    O httpx 0.28.1 não aceita ``[::1]`` em NO_PROXY/no_proxy:
    ``get_environment_proxies()`` gera mounts inválidos (``all://*[::1]``) e a
    construção de qualquer ``httpx.Client()``/``AsyncClient()`` explode com
    ``InvalidURL: Invalid port: ':1]'`` antes de qualquer requisição
    (encode/httpx#3221). O sandbox exporta NO_PROXY com ``[::1]`` etc., o que
    quebra os testes que constroem clientes httpx. A normalização mantém as
    demais entradas e o proxy intactos; só remove os colchetes das entradas
    IPv6 (dedup preservando a ordem).
    """
    entradas = []
    for entrada in valor.split(","):
        entrada = entrada.strip()
        if not entrada:
            continue
        m = _BRACKETED_IPV6_RE.match(entrada)
        if m and ":" in m.group(1):
            entrada = m.group(1) + (f":{m.group(2)}" if m.group(2) else "")
        if entrada not in entradas:
            entradas.append(entrada)
    return ",".join(entradas)


def _normalizar_variaveis_no_proxy():
    for var in ("NO_PROXY", "no_proxy"):
        valor = os.environ.get(var)
        if valor:
            os.environ[var] = _normalizar_no_proxy(valor)


# Normaliza no import: protege construções de clientes httpx em tempo de
# importação/coleta, antes das fixtures rodarem.
_normalizar_variaveis_no_proxy()


@pytest.fixture(autouse=True)
def _no_proxy_sem_colchetes(monkeypatch):
    """Normaliza NO_PROXY/no_proxy antes de cada teste.

    Garante que testes que alterem o ambiente, ou que rodem depois de um
    teardown que restaure o valor original, também vejam a forma nua que o
    httpx aceita (ver ``_normalizar_no_proxy``).
    """
    for var in ("NO_PROXY", "no_proxy"):
        valor = os.environ.get(var)
        if valor:
            monkeypatch.setenv(var, _normalizar_no_proxy(valor))


@pytest.fixture
def anyio_backend():
    """Configure the backend for anyio tests"""
    return 'asyncio'


@pytest.fixture
def mock_engine():
    """Mock JarvisEngine for testing"""
    from unittest.mock import Mock, patch

    with patch("pyttsx3.init"):
        try:
            from app.core.engine import JarvisEngine
        except Exception:
            JarvisEngine = MagicMock

        engine = JarvisEngine()
        engine.speak = Mock()
        engine.listen = Mock(return_value="test command")
        return engine


@pytest.fixture
def mock_system_commands():
    """Mock SystemCommands for testing"""
    from unittest.mock import Mock

    try:
        from app.actions.system_commands import SystemCommands
    except Exception:
        SystemCommands = MagicMock

    sys_cmd = SystemCommands()
    sys_cmd.type_text = Mock()
    sys_cmd.press_key = Mock()
    sys_cmd.hotkey = Mock()
    return sys_cmd
