"""Adaptadores reais (lazy): nada pesado é importado na importação do
pacote, nenhuma rede/credencial aqui. No aparelho, quem instancia é a
camada Android; na VM/port, importar este módulo é seguro sem as libs.
"""
from __future__ import annotations

try:
    from .core import ExecResult
except ImportError:
    from core import ExecResult


class OpenWakeWordDetector:
    """Wake word local via openWakeWord. Áudio nunca sai do aparelho
    antes da wake: score() roda no processo local, frame a frame.

    Requer `openwakeword` + modelo 'hey_jarvis' treinado/convertido no
    aparelho (gate do Comandante: instalar build/modelo). Sem a lib,
    falha alto e claro na construção — nunca degrada para nuvem.
    """
    def __init__(self, model_path: str, model_name: str = "hey_jarvis"):
        try:
            from openwakeword.model import Model
        except ImportError as exc:
            raise RuntimeError(
                "openwakeword não instalado neste ambiente; wake word "
                "local indisponível (sem fallback de nuvem por desenho)"
            ) from exc
        self._model = Model(wakeword_models=[model_path])
        self._name = model_name

    def score(self, frame: bytes) -> float:
        import numpy as np  # dependência do próprio openWakeWord
        audio = np.frombuffer(frame, dtype=np.int16)
        scores = self._model.predict(audio)
        if isinstance(scores, dict):
            return float(scores.get(self._name, max(scores.values(),
                                                     default=0.0)))
        return float(scores)


class NullVoiceId:
    """Fail-closed explícito enquanto Voice ID real não existe:
    escopo sensível é sempre recusado, nunca liberado por omissão."""
    def verify(self, frames: list[bytes]) -> bool:
        return False


class CallableExecutor:
    """Ponte p/ executor LAN existente: recebe função que monta o
    envelope assinado (dot_envelope) e devolve (ok, mensagem)."""
    def __init__(self, send):
        self._send = send

    def execute(self, intent) -> ExecResult:
        ok, message = self._send(intent.kind, intent.scope, intent.slots)
        return ExecResult(bool(ok), str(message))
