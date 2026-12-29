"""DOT (falar com o agente sem abrir tela) + Modo Gamer.

Núcleo testável portado em 29/12/2026: envelope assinado entre pares
LAN, parser determinístico PT-BR, máquina de estados
wake->captura->intenção->execução->resposta, registro de voz corrigível
com consentimento e redação, fila de sync idempotente e executor do
Modo Gamer (liga/restaura com snapshot). Sem rede e sem credencial
neste pacote: transporte, wake word, STT/TTS e efeitos no aparelho são
injetados pelos adaptadores (Android de referência em
mobile/android/dot-reference/, ainda não compilado nem fiado).
"""
from .core import DotCore, Event, ExecResult, SpeakerArbiter, State, route_agent
from .parser_ptbr import Intent, ParseResult, parse, parse_percent

__all__ = ["DotCore", "Event", "ExecResult", "SpeakerArbiter", "State",
           "route_agent", "Intent", "ParseResult", "parse", "parse_percent"]
