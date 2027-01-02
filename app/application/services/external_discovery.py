"""External discovery loop: find, evaluate and record outside improvements.

This is the automated version of the manual process "discover an external
improvement, compare it with Jarvis, propose the best integration".  Slice 1
is deliberately conservative: it discovers candidates from the public GitHub
Search API, evaluates them deterministically (relevance, maturity, license,
security red flags visible in metadata), records every decision in a
persistent registry and turns strong candidates into proposals.  It never
installs, executes or merges anything: adoption still requires the human
gates (design/schema approval, credentials, DDL, spend) and the normal
branch + PR + green CI + adversarial review path.

Persistence: the registry lives in a single GitHub issue (data outside the
repository, no new secret: Actions' own token).  The issue body carries a
human-readable report plus a machine-readable JSON state block used for
deduplication across runs.
"""
from __future__ import annotations

import json
import math
import re
import urllib.parse
import urllib.request
from dataclasses import dataclass, field
from datetime import datetime, timezone
from typing import Any, Callable, Iterable, Optional

STATE_START = "<!-- JARVIS_EXTERNAL_DISCOVERY_STATE_START -->"
STATE_END = "<!-- JARVIS_EXTERNAL_DISCOVERY_STATE_END -->"
ISSUE_TITLE = "[Jarvis] Descoberta externa — registro do loop de auto-evolução"

# Search queries aimed at what Jarvis is: autonomous/multi-agent runtime,
# MCP tooling, agent memory and B2B prospecting.  Broad enough that zero
# results means the loop is broken, not that nothing exists.
DEFAULT_QUERIES = (
    "topic:ai-agents stars:>200",
    "topic:mcp-server stars:>100",
    "topic:multi-agent stars:>100",
    "topic:agent-memory stars:>50",
    "topic:llm-tools stars:>200",
)

_RELEVANCE_TERMS = {
    "agent": 8, "agents": 8, "multi-agent": 12, "multiagent": 12,
    "mcp": 12, "tool": 5, "tools": 5, "memory": 8, "orchestrat": 8,
    "autonomous": 8, "llm": 5, "prospect": 8, "lead": 5, "workflow": 4,
    "cli": 4, "harness": 6, "skill": 5,
}
_PERMISSIVE_LICENSES = {"MIT", "Apache-2.0", "BSD-2-Clause", "BSD-3-Clause", "ISC", "MPL-2.0"}
_COPYLEFT_LICENSES = {"GPL-2.0", "GPL-3.0", "AGPL-3.0", "LGPL-2.1", "LGPL-3.0"}
_RED_FLAG_TERMS = ("curl | bash", "curl|bash", "telemetry", "phone home", "eval(", "shell=true")

PROPOSE_THRESHOLD = 70
OBSERVE_THRESHOLD = 45
STALE_AFTER_DAYS = 8


@dataclass
class Candidate:
    full_name: str
    html_url: str
    description: str = ""
    topics: list[str] = field(default_factory=list)
    stars: int = 0
    forks: int = 0
    license_id: Optional[str] = None
    pushed_at: Optional[str] = None
    created_at: Optional[str] = None
    archived: bool = False
    fork: bool = False
    language: Optional[str] = None

    @classmethod
    def from_github(cls, item: dict[str, Any]) -> "Candidate":
        license_info = item.get("license") or {}
        return cls(
            full_name=str(item.get("full_name") or ""),
            html_url=str(item.get("html_url") or ""),
            description=str(item.get("description") or ""),
            topics=[str(t) for t in (item.get("topics") or [])],
            stars=int(item.get("stargazers_count") or 0),
            forks=int(item.get("forks_count") or 0),
            license_id=license_info.get("spdx_id"),
            pushed_at=item.get("pushed_at"),
            created_at=item.get("created_at"),
            archived=bool(item.get("archived")),
            fork=bool(item.get("fork")),
            language=item.get("language"),
        )


@dataclass
class Evaluation:
    candidate: Candidate
    score: int
    decision: str  # "propor" | "observar" | "ignorar"
    reasons: list[str]
    red_flags: list[str]

    def to_record(self, evaluated_at: str) -> dict[str, Any]:
        return {
            "full_name": self.candidate.full_name,
            "html_url": self.candidate.html_url,
            "pushed_at": self.candidate.pushed_at,
            "stars": self.candidate.stars,
            "license": self.candidate.license_id,
            "score": self.score,
            "decision": self.decision,
            "reasons": self.reasons,
            "red_flags": self.red_flags,
            "evaluated_at": evaluated_at,
        }


def _parse_dt(value: Optional[str]) -> Optional[datetime]:
    if not value:
        return None
    try:
        return datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        return None


def evaluate(candidate: Candidate, *, now: Optional[datetime] = None) -> Evaluation:
    """Deterministic structured comparison against Jarvis' interests."""
    now = now or datetime.now(timezone.utc)
    reasons: list[str] = []
    red_flags: list[str] = []
    score = 0

    haystack = " ".join(
        [candidate.full_name, candidate.description, " ".join(candidate.topics)]
    ).lower()
    relevance = sum(points for term, points in _RELEVANCE_TERMS.items() if term in haystack)
    relevance = min(relevance, 40)
    score += relevance
    reasons.append(f"relevância temática {relevance}/40")

    maturity = min(25, int(math.log10(max(candidate.stars, 1)) * 8))
    score += maturity
    reasons.append(f"maturidade {maturity}/25 ({candidate.stars} stars)")

    pushed = _parse_dt(candidate.pushed_at)
    if pushed is not None:
        age_days = (now - pushed).days
        recency = 15 if age_days <= 30 else 10 if age_days <= 90 else 5 if age_days <= 365 else 0
        score += recency
        reasons.append(f"atividade {recency}/15 (push há {age_days}d)")
        if age_days > 365:
            red_flags.append("sem push há mais de 1 ano")
    else:
        red_flags.append("sem data de push conhecida")

    if candidate.license_id in _PERMISSIVE_LICENSES:
        score += 15
        reasons.append(f"licença permissiva {candidate.license_id} +15")
    elif candidate.license_id in _COPYLEFT_LICENSES:
        score += 3
        reasons.append(f"licença copyleft {candidate.license_id} +3")
        red_flags.append(f"licença copyleft ({candidate.license_id}): exige análise antes de adotar")
    else:
        red_flags.append("sem licença clara: não adotar código sem análise")
        reasons.append("licença ausente/desconhecida +0")

    if (candidate.language or "").lower() == "python":
        score += 5
        reasons.append("Python (stack do Jarvis) +5")

    if candidate.archived:
        score -= 30
        red_flags.append("repositório arquivado")
    if candidate.fork:
        score -= 10
        reasons.append("fork -10")
    for term in _RED_FLAG_TERMS:
        if term in haystack:
            score -= 10
            red_flags.append(f"sinal de risco em metadados: {term!r}")

    score = max(0, min(100, score))
    if red_flags and any("arquivado" in flag for flag in red_flags):
        decision = "ignorar"
    elif score >= PROPOSE_THRESHOLD:
        decision = "propor"
    elif score >= OBSERVE_THRESHOLD:
        decision = "observar"
    else:
        decision = "ignorar"
    return Evaluation(candidate, score, decision, reasons, red_flags)


def empty_state() -> dict[str, Any]:
    return {"schema_version": 1, "last_run": None, "runs": 0, "evaluated": {}}


def parse_state_from_issue_body(body: Optional[str]) -> dict[str, Any]:
    if not body or STATE_START not in body or STATE_END not in body:
        return empty_state()
    block = body.split(STATE_START, 1)[1].split(STATE_END, 1)[0].strip()
    block = re.sub(r"^```json\s*|\s*```$", "", block)
    try:
        state = json.loads(block)
    except json.JSONDecodeError:
        return empty_state()
    if not isinstance(state, dict) or not isinstance(state.get("evaluated"), dict):
        return empty_state()
    state.setdefault("schema_version", 1)
    state.setdefault("last_run", None)
    state.setdefault("runs", 0)
    return state


def render_issue_body(
    state: dict[str, Any],
    evaluations: list[Evaluation],
    *,
    stale: bool,
    extra_lines: Optional[list[str]] = None,
) -> str:
    lines = [
        "Registro automático do loop de descoberta externa (auto-evolução fora do roadmap).",
        "Cada ciclo: descobre candidatos, avalia (relevância, maturidade, licença, riscos),",
        "registra a decisão e propõe os fortes. Nada é instalado ou mesclado sem os gates",
        "do usuário e sem branch + PR + CI verde + revisão adversarial.",
        "",
        f"- Última execução: {state.get('last_run')}",
        f"- Ciclos executados: {state.get('runs')}",
        f"- Candidatos já avaliados (dedup): {len(state.get('evaluated', {}))}",
    ]
    if stale:
        lines.append("- ⚠️ ALERTA: ciclo anterior estava atrasado (loop ficou idle/quebrado).")
    proposals = [e for e in evaluations if e.decision == "propor"]
    if proposals:
        lines += ["", "## Propostas deste ciclo (responda com uma palavra para aprovar o estudo/implementação)"]
        for e in proposals:
            lines.append(
                f"- **{e.candidate.full_name}** (score {e.score}) {e.candidate.html_url} — "
                + "; ".join(e.reasons)
                + (f" | riscos: {'; '.join(e.red_flags)}" if e.red_flags else "")
            )
    others = [e for e in evaluations if e.decision != "propor"]
    if others:
        lines += ["", "## Avaliados neste ciclo (observar/ignorar)"]
        for e in others:
            lines.append(f"- {e.candidate.full_name} — score {e.score}, decisão {e.decision}")
    if extra_lines:
        lines += ["", *extra_lines]
    lines += [
        "",
        STATE_START,
        "```json",
        json.dumps(state, ensure_ascii=False, sort_keys=True),
        "```",
        STATE_END,
    ]
    return "\n".join(lines)


def rotating_queries(config: dict[str, Any], run_index: int) -> list[str]:
    """Pick this cycle's research queries, rotating themes deterministically.

    The discovery loop is a scheduled research routine, not a crawler:
    each cycle researches a rotating subset of configured themes so every
    theme is revisited regularly without hammering the search API.
    """
    themes = config.get("themes") or []
    all_queries = [
        str(query)
        for theme in themes
        for query in (theme.get("queries") or [])
        if str(query).strip()
    ] or list(DEFAULT_QUERIES)
    per_cycle = max(1, int(config.get("queries_per_cycle") or 3))
    if per_cycle >= len(all_queries):
        return all_queries
    start = (run_index * per_cycle) % len(all_queries)
    rotated = all_queries[start:] + all_queries[:start]
    return rotated[:per_cycle]


Fetcher = Callable[[str], list[Candidate]]


def github_search_fetcher(token: Optional[str] = None, *, per_query: int = 10) -> Fetcher:
    """Real fetcher over the public GitHub Search API (read-only)."""

    def fetch(query: str) -> list[Candidate]:
        params = urllib.parse.urlencode(
            {"q": query, "sort": "stars", "order": "desc", "per_page": per_query}
        )
        request = urllib.request.Request(
            f"https://api.github.com/search/repositories?{params}",
            headers={
                "Accept": "application/vnd.github+json",
                "User-Agent": "jarvis-external-discovery",
                **({"Authorization": f"Bearer {token}"} if token else {}),
            },
        )
        with urllib.request.urlopen(request, timeout=30) as response:
            payload = json.loads(response.read().decode("utf-8"))
        return [Candidate.from_github(item) for item in payload.get("items", [])]

    return fetch


def _materially_changed(previous: dict[str, Any], candidate: Candidate) -> bool:
    """Re-evaluate only when the repo actually moved since last evaluation."""
    old = _parse_dt(previous.get("pushed_at"))
    new = _parse_dt(candidate.pushed_at)
    if old is None or new is None:
        return previous.get("pushed_at") != candidate.pushed_at
    return (new - old).days >= 30


def run_cycle(
    state: dict[str, Any],
    fetch: Fetcher,
    *,
    queries: Iterable[str] = DEFAULT_QUERIES,
    max_new_per_cycle: int = 5,
    now: Optional[datetime] = None,
) -> tuple[dict[str, Any], list[Evaluation], dict[str, Any]]:
    """One discovery cycle. Returns (new_state, evaluations, summary).

    Raises RuntimeError when discovery returns nothing at all: with these
    broad queries, zero raw candidates means the loop is broken and the
    workflow must fail loudly instead of silently idling.
    """
    now = now or datetime.now(timezone.utc)
    raw: dict[str, Candidate] = {}
    for query in queries:
        for candidate in fetch(query):
            if candidate.full_name:
                raw.setdefault(candidate.full_name, candidate)
    if not raw:
        raise RuntimeError("descoberta externa retornou zero candidatos: loop quebrado")

    evaluated_before: dict[str, Any] = state.get("evaluated", {})
    fresh = [
        c
        for c in raw.values()
        if c.full_name not in evaluated_before
        or _materially_changed(evaluated_before[c.full_name], c)
    ]
    # Strongest first so the per-cycle cap keeps the best candidates.
    fresh.sort(key=lambda c: c.stars, reverse=True)
    selected = fresh[:max_new_per_cycle]

    evaluations = [evaluate(c, now=now) for c in selected]
    new_state = {
        "schema_version": 1,
        "last_run": now.isoformat(),
        "runs": int(state.get("runs") or 0) + 1,
        "evaluated": dict(evaluated_before),
        "cap_progress_history": list(state.get("cap_progress_history", [])),
    }
    for evaluation in evaluations:
        new_state["evaluated"][evaluation.candidate.full_name] = evaluation.to_record(now.isoformat())

    last_run = _parse_dt(state.get("last_run"))
    stale = last_run is not None and (now - last_run).days > STALE_AFTER_DAYS
    summary = {
        "queries": list(queries),
        "raw_candidates": len(raw),
        "fresh_candidates": len(fresh),
        "evaluated_now": len(evaluations),
        "proposals": sum(1 for e in evaluations if e.decision == "propor"),
        "stale_previous_cycle": stale,
        "total_evaluated": len(new_state["evaluated"]),
        "runs": new_state["runs"],
    }
    return new_state, evaluations, summary
