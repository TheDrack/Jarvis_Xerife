"""Parser determinístico PT-BR de intenções do DOT (sem IA, sem rede).

Primeira linha sempre: método cristalizado resolve localmente; só o que
o parser não reconhece (ou pergunta aberta, ex. "explica o projeto
Jarvis") cai para agente. Nunca inventa execução: desconhecido vira
intenção ``unknown`` com ``requires_agent=True``.

Escopos alinhados aos contratos existentes (dot_voice_log/dot_envelope):
media, navigate, power, agent.dispatch. Escopo sensível
(power/agent.dispatch/credential/payment) exige Voice ID fail-closed —
quem barra é o núcleo (core.py), o parser só declara.
"""
from __future__ import annotations

import re
import unicodedata
from dataclasses import dataclass, field

SENSITIVE_SCOPES = {"power", "agent.dispatch", "credential", "payment"}


@dataclass
class Intent:
    kind: str                      # media.play, volume.set, document.open, ...
    scope: str                     # media | navigate | power | agent.dispatch
    slots: dict = field(default_factory=dict)
    crystallized: bool = True      # método determinístico local
    requires_agent: bool = False   # pergunta aberta / desconhecido
    raw: str = ""                  # trecho original que gerou a intenção

    @property
    def sensitive(self) -> bool:
        return self.scope in SENSITIVE_SCOPES

    @property
    def method_id(self) -> str:
        target = self.slots.get("doc") or self.slots.get("query")
        return f"{self.kind}:{target}" if target else self.kind


@dataclass
class ParseResult:
    intents: list
    private: bool = False          # ele disse "isso não sobe"
    normalized: str = ""


def normalize(text: str) -> str:
    text = unicodedata.normalize("NFKD", (text or "").lower())
    text = "".join(c for c in text if not unicodedata.combining(c))
    text = re.sub(r"[^\w\s%]", " ", text)
    return re.sub(r"\s+", " ", text).strip()


# --- números PT-BR (0-100) -------------------------------------------------
_UNITS = {"zero": 0, "um": 1, "uma": 1, "dois": 2, "duas": 2, "tres": 3,
          "quatro": 4, "cinco": 5, "seis": 6, "sete": 7, "oito": 8,
          "nove": 9, "dez": 10, "onze": 11, "doze": 12, "treze": 13,
          "quatorze": 14, "catorze": 14, "quinze": 15, "dezesseis": 16,
          "dezessete": 17, "dezoito": 18, "dezenove": 19}
_TENS = {"vinte": 20, "trinta": 30, "quarenta": 40, "cinquenta": 50,
         "sessenta": 60, "setenta": 70, "oitenta": 80, "noventa": 90,
         "cem": 100, "cento": 100}


def parse_percent(text: str) -> int | None:
    """'30', '30%', 'trinta por cento', 'quarenta e cinco por cento'."""
    m = re.search(r"(\d{1,3})\s*(?:%|por\s*cento)?", text)
    if m and ("%" in text or "por cento" in text or "volume" in text):
        return max(0, min(100, int(m.group(1))))
    words = text.split()
    for i, w in enumerate(words):
        if w in _TENS:
            value = _TENS[w]
            if i + 2 < len(words) and words[i + 1] == "e" and words[i + 2] in _UNITS:
                value += _UNITS[words[i + 2]]
            return max(0, min(100, value))
        if w in _UNITS and i + 2 < len(words) and words[i + 1:i + 3] == ["por", "cento"]:
            return _UNITS[w]
    return None


# --- documentos conhecidos (id estável p/ executor LAN) --------------------
_DOCS = {
    "curriculo": "curriculo",
    "carteira de trabalho": "carteira_trabalho",
    "carteira": "carteira_trabalho",
    "ctps": "carteira_trabalho",
}

_VERBS = ("coloca|bota|poe|toca|assistir|assiste|abre|abrir|mostra|mostrar|"
          "abaixa|abaixar|aumenta|aumentar|diminui|sobe|desce|pausa|pausar|"
          "para|continua|desliga|desligar|liga|ligar|explica|explicar|"
          "manda|pede|silencia|muta")
_SPLIT = re.compile(rf"(?:\s+depois\s+|\s*,\s*|\s+e\s+)(?=(?:{_VERBS})\b)")


def _strip_wake(text: str) -> str:
    return re.sub(r"^(hey|ei|oi|ola)?\s*jarvis\s+", "", text).strip()


def _parse_segment(seg: str) -> list[Intent]:
    s = seg.strip()
    if not s:
        return []

    # dispatch p/ outro agente: escopo sensível, nunca cristalizado local
    m = re.match(r"(?:manda|pede|pergunta)\s+(?:pro|para o|pra)\s+"
                 r"(claude|chatgpt|mini|grok|qwen|buffy)\b\s*(.*)", s)
    if m:
        return [Intent("agent.dispatch", "agent.dispatch",
                       {"agent": m.group(1), "task": m.group(2).strip()},
                       crystallized=False, requires_agent=True, raw=seg)]

    # power: sensível + confirmação no envelope; parser só declara
    if re.search(r"\b(desliga|desligar|apaga)\b.*\b(projetor|tela|tv)\b", s) or \
            re.fullmatch(r"(desliga|desligar)(\s+no\s+power)?", s):
        return [Intent("projector.power_off", "power", {}, raw=seg)]
    if re.search(r"\b(liga|ligar|acende)\b.*\b(projetor|tela|tv)\b", s):
        return [Intent("projector.power_on", "power", {}, raw=seg)]

    # volume percentual / direção / mudo
    if "volume" in s or re.search(r"\b(mudo|silencia|muta)\b", s):
        if re.search(r"\b(mudo|silencia|muta)\b", s) and "volume" not in s:
            return [Intent("volume.mute", "media", {}, raw=seg)]
        pct = parse_percent(s)
        if pct is not None:
            return [Intent("volume.set", "media", {"percent": pct}, raw=seg)]
        if re.search(r"\b(abaixa|abaixar|diminui|desce|baixa)\b", s):
            return [Intent("volume.down", "media", {}, raw=seg)]
        if re.search(r"\b(aumenta|aumentar|sobe|alta|alto)\b", s):
            return [Intent("volume.up", "media", {}, raw=seg)]
        return [Intent("unknown", "media", {"text": s},
                       crystallized=False, requires_agent=True, raw=seg)]

    # abrir documento(s): "abre curriculo e carteira de trabalho"
    m = re.match(r"(?:abre|abrir|mostra|mostrar)\s+(?:o\s+|a\s+|meu\s+|minha\s+)?(.+)", s)
    if m:
        targets = re.split(r"\s+e\s+", m.group(1))
        intents = []
        for t in targets:
            t = re.sub(r"^(o|a|meu|minha)\s+", "", t.strip())
            doc = _DOCS.get(t)
            if doc is None:  # documento desconhecido: nome vai no slot, executor decide
                doc = t.replace(" ", "_")
            intents.append(Intent("document.open", "navigate", {"doc": doc}, raw=seg))
        return intents

    # mídia: "coloca desenho", "toca galinha pintadinha", "pausa o desenho"
    if re.search(r"\b(pausa|pausar|para)\b", s):
        return [Intent("media.pause", "media", {}, raw=seg)]
    if re.search(r"\b(continua|retoma)\b", s):
        return [Intent("media.resume", "media", {}, raw=seg)]
    m = re.match(r"(?:coloca|bota|poe|toca|assiste|assistir)\s+"
                 r"(?:o\s+|a\s+|um\s+|uma\s+)?(.+)", s)
    if m:
        query = m.group(1).strip()
        return [Intent("media.play", "media", {"query": query}, raw=seg)]

    # pergunta aberta: agente, nunca método cristalizado fingido
    if re.search(r"\b(explica|explicar|o que e|como funciona|me conta|"
                 r"por que|qual|quais|quem)\b", s):
        topic = re.sub(r"^(explica|explicar|me\s+explica|o que e|"
                       r"como funciona)\s+(o\s+|a\s+)?", "", s).strip()
        return [Intent("agent.explain", "agent.read", {"topic": topic or s},
                       crystallized=False, requires_agent=True, raw=seg)]

    return [Intent("unknown", "agent.read", {"text": s},
                   crystallized=False, requires_agent=True, raw=seg)]


def parse(text: str) -> ParseResult:
    """Transcrição (sem wake) -> intenções ordenadas. Determinístico."""
    norm = _strip_wake(normalize(text))
    private = "isso nao sobe" in norm
    if private:
        norm = norm.replace("isso nao sobe", "").strip(" ,")
    intents: list[Intent] = []
    for seg in _SPLIT.split(norm):
        intents.extend(_parse_segment(seg))
    if not intents:
        intents = [Intent("unknown", "agent.read", {"text": norm},
                          crystallized=False, requires_agent=True, raw=norm)]
    return ParseResult(intents=intents, private=private, normalized=norm)
