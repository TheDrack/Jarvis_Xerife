"""Self-funding loop: monetization research -> evaluation -> decision ->
experiment -> accounting.

Separate from auto-evolution (capabilities/roadmap). The goal here is
revenue: the Jarvis researches autonomous ways to make money, evaluates
them against hard user gates, runs small measurable experiments and keeps
a ledger of what the revenue can pay for (better tools).

Hard gates (never bypassed by this module):
- no spending, no account creation in the user's name, no production DDL;
- no message dispatch outside the already-approved sales policy;
- ideas needing capital, CNPJ, a platform account or external approval
  become recorded proposals for the user, never executions.

Code lives in the repository; operational data lives in the store
(JSONL file outside the repo by default, Supabase in a later slice).
"""
from __future__ import annotations

import hashlib
import json
import re
import unicodedata
from dataclasses import asdict, dataclass, field
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Iterable, Optional, Protocol

DECISIONS = ("testar", "propor", "descartar")
EXPERIMENT_STATUSES = ("ativo", "escalado", "encerrado", "proposto")
LEDGER_KINDS = ("receita", "custo", "custo_evitado")

# An idea at/above this score may become an experiment (if gate-free).
MIN_EXPERIMENT_SCORE = 55
# Anti-noise: candidates evaluated per research cycle.
MAX_IDEAS_PER_CYCLE = 5
# Health: a cycle older than this means the loop is idle/broken.
IDLE_AFTER_DAYS = 10
# Initial revenue goal set by the user (first R$ 1.000).
REVENUE_GOAL_BRL = 1000.0


def _now(now: Optional[datetime] = None) -> datetime:
    return now or datetime.now(timezone.utc)


def normalize_title(title: str) -> str:
    text = unicodedata.normalize("NFKD", title or "")
    text = "".join(c for c in text if not unicodedata.combining(c))
    return re.sub(r"[^a-z0-9]+", " ", text.casefold()).strip()


def idea_id(title: str) -> str:
    digest = hashlib.sha256(normalize_title(title).encode("utf-8")).hexdigest()
    return f"idea-{digest[:16]}"


@dataclass
class MonetizationIdea:
    """One candidate way for the Jarvis to generate revenue."""

    title: str
    summary: str = ""
    source: str = "research"
    source_uri: Optional[str] = None
    # 0..10 scales, higher is better unless noted.
    effort: int = 5            # higher = more effort (worse)
    cost_brl: float = 0.0      # upfront cost; >0 hits the spending gate
    days_to_first_revenue: int = 30
    capability_fit: int = 5    # fit with what the Jarvis already does
    legal_risk: int = 0        # 0..10, higher = worse (LGPD/legal)
    requires_account: bool = False   # platform account in user's name
    requires_cnpj: bool = False
    requires_capital: bool = False
    requires_dispatch: bool = False  # messaging outside approved policy
    new_fact: bool = False     # reopens a previously discarded idea
    # Facts backing the score inputs (visible demand, ready tooling...).
    # Recorded verbatim in the evaluation rationale; never invented here.
    evidence: list[str] = field(default_factory=list)
    # Optional designed experiment: hypothesis, metric, days,
    # kill_criterion, scale_criterion. Falls back to generic defaults.
    experiment: dict[str, Any] = field(default_factory=dict)

    @property
    def id(self) -> str:
        return idea_id(self.title)

    @property
    def gate_blockers(self) -> list[str]:
        blockers = []
        if self.cost_brl > 0:
            blockers.append(f"custo inicial R$ {self.cost_brl:.2f} (gate de gasto)")
        if self.requires_account:
            blockers.append("exige conta em plataforma em nome do usuário")
        if self.requires_cnpj:
            blockers.append("exige CNPJ")
        if self.requires_capital:
            blockers.append("exige capital")
        if self.requires_dispatch:
            blockers.append("exige disparo fora da política de vendas aprovada")
        return blockers


@dataclass
class Evaluation:
    idea_id: str
    title: str
    score: int
    decision: str  # testar | propor | descartar
    rationale: list[str] = field(default_factory=list)
    evaluated_at: str = ""


def evaluate_idea(idea: MonetizationIdea, now: Optional[datetime] = None) -> Evaluation:
    """Score an idea 0..100 and decide testar/propor/descartar.

    Zero-cost first: cost, effort, slow revenue and legal risk subtract;
    capability fit adds. Any hard gate forces ``propor`` regardless of
    score; high legal risk forces ``descartar``.
    """
    rationale: list[str] = []
    score = 40
    score += max(0, min(10, idea.capability_fit)) * 4
    rationale.append(f"encaixe com capacidades atuais: {idea.capability_fit}/10")
    score -= max(0, min(10, idea.effort)) * 2
    rationale.append(f"esforço estimado: {idea.effort}/10")
    if idea.cost_brl <= 0:
        score += 10
        rationale.append("custo zero para testar")
    else:
        score -= min(20, int(idea.cost_brl // 50) + 5)
        rationale.append(f"custo inicial R$ {idea.cost_brl:.2f}")
    if idea.days_to_first_revenue <= 14:
        score += 10
        rationale.append(f"primeira receita em ~{idea.days_to_first_revenue} dias")
    elif idea.days_to_first_revenue <= 45:
        score += 4
        rationale.append(f"primeira receita em ~{idea.days_to_first_revenue} dias")
    else:
        score -= 6
        rationale.append(f"primeira receita lenta (~{idea.days_to_first_revenue} dias)")
    score -= max(0, min(10, idea.legal_risk)) * 3
    if idea.legal_risk:
        rationale.append(f"risco legal/LGPD: {idea.legal_risk}/10")
    score = max(0, min(100, score))

    evidence = idea.evidence if isinstance(idea.evidence, (list, tuple)) else []
    for fact in evidence[:10]:
        text = str(fact).strip()
        if text:
            rationale.append(f"evidência: {text[:300]}")

    blockers = idea.gate_blockers
    if idea.legal_risk >= 8:
        decision = "descartar"
        rationale.append("descartada: risco legal/LGPD alto demais")
    elif blockers:
        decision = "propor"
        rationale.append("proposta ao usuário (gate): " + "; ".join(blockers))
    elif score >= MIN_EXPERIMENT_SCORE:
        decision = "testar"
        rationale.append(f"score {score} >= {MIN_EXPERIMENT_SCORE} e sem gates: vira experimento")
    else:
        decision = "descartar"
        rationale.append(f"score {score} < {MIN_EXPERIMENT_SCORE}: descartada neste ciclo")
    return Evaluation(
        idea_id=idea.id, title=idea.title, score=score, decision=decision,
        rationale=rationale, evaluated_at=_now(now).isoformat(),
    )


@dataclass
class Experiment:
    """A small, measurable revenue experiment with kill/scale criteria."""

    id: str
    idea_id: str
    title: str
    hypothesis: str
    metric: str
    started_at: str
    deadline: str
    kill_criterion: str
    scale_criterion: str
    status: str = "ativo"
    metrics: dict[str, float] = field(default_factory=dict)


def experiment_from_evaluation(
    idea: MonetizationIdea, evaluation: Evaluation,
    now: Optional[datetime] = None, days: int = 30,
) -> Experiment:
    start = _now(now)
    status = "ativo" if evaluation.decision == "testar" else "proposto"
    design = idea.experiment if isinstance(idea.experiment, dict) else {}

    def _text(key: str, fallback: str) -> str:
        value = design.get(key)
        return str(value).strip()[:500] if isinstance(value, str) and value.strip() else fallback

    design_days = design.get("days")
    if (
        isinstance(design_days, int)
        and not isinstance(design_days, bool)
        and 1 <= design_days <= 365
    ):
        days = design_days
    return Experiment(
        id=f"exp-{idea.id.removeprefix('idea-')}",
        idea_id=idea.id,
        title=idea.title,
        hypothesis=_text(
            "hypothesis",
            idea.summary or f"{idea.title} gera receita com custo zero.",
        ),
        metric=_text("metric", "receita_brl"),
        started_at=start.isoformat(),
        deadline=(start + timedelta(days=days)).isoformat(),
        kill_criterion=_text(
            "kill_criterion", "sem receita nem sinal de demanda até o prazo"
        ),
        scale_criterion=_text(
            "scale_criterion", "primeira receita registrada e custo zero mantido"
        ),
        status=status,
    )


def prospecto_experiment(now: Optional[datetime] = None) -> Experiment:
    """Experiment #1, already running: Jarvis Prospecto B2B list sales."""
    start = _now(now)
    return Experiment(
        id="exp-prospecto",
        idea_id=idea_id("Jarvis Prospecto: lista B2B qualificada"),
        title="Jarvis Prospecto: lista B2B qualificada",
        hypothesis=(
            "Empresas B2B da Grande Florianópolis pagam por lista de empresas "
            "ativas do segmento delas, com CNPJ/telefone/e-mail conferidos "
            "(lançamento R$ 99/116 leads; usuário fecha via Pix PF)."
        ),
        metric="receita_brl",
        started_at=start.isoformat(),
        deadline=(start + timedelta(days=30)).isoformat(),
        kill_criterion="30 dias de contatos sem nenhuma venda nem amostra pedida",
        scale_criterion="primeira venda fechada; depois recorrência R$ 197/mês",
        status="ativo",
        metrics={"contatos_whatsapp": 0, "respostas": 0, "amostras": 0,
                 "vendas": 0, "receita_brl": 0},
    )


@dataclass
class LedgerEntry:
    kind: str  # receita | custo | custo_evitado
    amount_brl: float
    description: str
    experiment_id: Optional[str] = None
    recorded_at: str = ""


class SelfFundingStore:
    """Append-only JSONL store for loop state (data, outside the repo).

    Records: research runs, evaluations, experiments, metric updates and
    ledger entries. Later slices can back this with Supabase; the record
    shapes are the contract.
    """

    def __init__(self, path: Path) -> None:
        self.path = Path(path)

    def append(self, record_type: str, payload: dict[str, Any]) -> None:
        self.path.parent.mkdir(parents=True, exist_ok=True)
        line = json.dumps({"type": record_type, **payload}, ensure_ascii=False)
        with self.path.open("a", encoding="utf-8") as fh:
            fh.write(line + "\n")

    def records(self, record_type: Optional[str] = None) -> list[dict[str, Any]]:
        if not self.path.exists():
            return []
        out = []
        for line in self.path.read_text(encoding="utf-8").splitlines():
            if not line.strip():
                continue
            record = json.loads(line)
            if record_type is None or record.get("type") == record_type:
                out.append(record)
        return out

    def evaluated_idea_ids(self) -> dict[str, str]:
        """idea_id -> latest decision."""
        decisions: dict[str, str] = {}
        for record in self.records("evaluation"):
            decisions[record["idea_id"]] = record["decision"]
        return decisions

    def experiments(self) -> dict[str, dict[str, Any]]:
        experiments: dict[str, dict[str, Any]] = {}
        for record in self.records():
            if record.get("type") == "experiment":
                experiments[record["id"]] = record
            elif record.get("type") == "experiment_metrics":
                exp = experiments.get(record["experiment_id"])
                if exp is not None:
                    exp.setdefault("metrics", {}).update(record["metrics"])
                    if record.get("status"):
                        exp["status"] = record["status"]
        return experiments

    def ledger(self) -> list[dict[str, Any]]:
        return self.records("ledger")

    def last_run_at(self) -> Optional[datetime]:
        runs = self.records("research_run")
        if not runs:
            return None
        return datetime.fromisoformat(runs[-1]["ran_at"])


class ResearchSource(Protocol):
    """A source of monetization candidates for one research cycle."""

    def research(self, topics: list[str]) -> Iterable[MonetizationIdea]:
        ...


class CatalogResearchSource:
    """Reads the versioned research catalog (queries + seed candidates).

    The catalog is code/config in the repo; what each cycle found and
    decided is data in the store. Web/GitHub research routines feed new
    candidates into the same shape in later slices.
    """

    def __init__(self, catalog_path: Path) -> None:
        self.catalog_path = Path(catalog_path)

    def catalog(self) -> dict[str, Any]:
        return json.loads(self.catalog_path.read_text(encoding="utf-8"))

    def topics(self) -> list[str]:
        return list(self.catalog().get("topics", []))

    def research(self, topics: list[str]) -> Iterable[MonetizationIdea]:
        for raw in self.catalog().get("seed_ideas", []):
            yield MonetizationIdea(**raw)


def run_cycle(
    store: SelfFundingStore,
    source: ResearchSource,
    topics: Optional[list[str]] = None,
    now: Optional[datetime] = None,
    max_ideas: int = MAX_IDEAS_PER_CYCLE,
) -> dict[str, Any]:
    """One research -> evaluation -> decision -> experiment cycle.

    Dedup: already-evaluated ideas are skipped; a discarded idea only
    reopens with ``new_fact=True``. Gate-blocked ideas become proposals
    (recorded experiments with status ``proposto``), never executions.
    """
    moment = _now(now)
    topics = topics or []
    known = store.evaluated_idea_ids()
    evaluations: list[Evaluation] = []
    experiments: list[Experiment] = []
    skipped: list[str] = []

    for idea in source.research(topics):
        if len(evaluations) >= max_ideas:
            break
        previous = known.get(idea.id)
        if previous is not None and not (previous == "descartar" and idea.new_fact):
            skipped.append(idea.title)
            continue
        evaluation = evaluate_idea(idea, now=moment)
        evaluations.append(evaluation)
        store.append("evaluation", asdict(evaluation))
        if evaluation.decision in ("testar", "propor"):
            experiment = experiment_from_evaluation(idea, evaluation, now=moment)
            experiments.append(experiment)
            store.append("experiment", asdict(experiment))

    # Experiment #1 (Prospecto) is always visible to the loop.
    if "exp-prospecto" not in store.experiments():
        prospecto = prospecto_experiment(now=moment)
        experiments.append(prospecto)
        store.append("experiment", asdict(prospecto))

    store.append("research_run", {
        "ran_at": moment.isoformat(),
        "topics": topics,
        "evaluated": [e.idea_id for e in evaluations],
        "skipped_duplicates": skipped,
    })
    return {
        "ran_at": moment.isoformat(),
        "topics": topics,
        "evaluations": [asdict(e) for e in evaluations],
        "experiments_created": [asdict(e) for e in experiments],
        "skipped_duplicates": skipped,
    }


def record_ledger(
    store: SelfFundingStore, kind: str, amount_brl: float, description: str,
    experiment_id: Optional[str] = None, now: Optional[datetime] = None,
) -> LedgerEntry:
    if kind not in LEDGER_KINDS:
        raise ValueError(f"invalid ledger kind: {kind}")
    if amount_brl < 0:
        raise ValueError("amount_brl must be >= 0")
    entry = LedgerEntry(
        kind=kind, amount_brl=float(amount_brl), description=description,
        experiment_id=experiment_id, recorded_at=_now(now).isoformat(),
    )
    store.append("ledger", asdict(entry))
    return entry


def record_metrics(
    store: SelfFundingStore, experiment_id: str, metrics: dict[str, float],
    status: Optional[str] = None, now: Optional[datetime] = None,
) -> None:
    if status is not None and status not in EXPERIMENT_STATUSES:
        raise ValueError(f"invalid experiment status: {status}")
    store.append("experiment_metrics", {
        "experiment_id": experiment_id, "metrics": metrics,
        "status": status, "recorded_at": _now(now).isoformat(),
    })


def accounting(store: SelfFundingStore) -> dict[str, Any]:
    totals = {kind: 0.0 for kind in LEDGER_KINDS}
    by_experiment: dict[str, float] = {}
    for entry in store.ledger():
        totals[entry["kind"]] += float(entry["amount_brl"])
        if entry["kind"] == "receita" and entry.get("experiment_id"):
            by_experiment[entry["experiment_id"]] = (
                by_experiment.get(entry["experiment_id"], 0.0)
                + float(entry["amount_brl"])
            )
    balance = totals["receita"] - totals["custo"]
    return {
        "receita_brl": totals["receita"],
        "custo_brl": totals["custo"],
        "custo_evitado_brl": totals["custo_evitado"],
        "saldo_para_ferramentas_brl": balance,
        "meta_brl": REVENUE_GOAL_BRL,
        "meta_percentual": round(100.0 * totals["receita"] / REVENUE_GOAL_BRL, 1),
        "receita_por_experimento": by_experiment,
    }


def health(store: SelfFundingStore, now: Optional[datetime] = None) -> dict[str, Any]:
    moment = _now(now)
    last = store.last_run_at()
    idle = last is None or (moment - last) > timedelta(days=IDLE_AFTER_DAYS)
    experiments = store.experiments()
    return {
        "last_run_at": last.isoformat() if last else None,
        "idle": idle,
        "idle_alert": (
            "loop de auto-suprimento sem ciclo recente; verificar agendamento"
            if idle else None
        ),
        "active_experiments": [
            e["id"] for e in experiments.values() if e.get("status") == "ativo"
        ],
        "proposed_experiments": [
            e["id"] for e in experiments.values() if e.get("status") == "proposto"
        ],
    }


def render_report(store: SelfFundingStore, now: Optional[datetime] = None) -> str:
    """Readable report for the user: revenue, experiments, proposals."""
    acc = accounting(store)
    state = health(store, now=now)
    lines = [
        "# Auto-suprimento do Jarvis",
        "",
        f"- Receita registrada: R$ {acc['receita_brl']:.2f} "
        f"({acc['meta_percentual']}% da meta inicial de R$ {acc['meta_brl']:.2f})",
        f"- Custos: R$ {acc['custo_brl']:.2f} | custos evitados: "
        f"R$ {acc['custo_evitado_brl']:.2f}",
        f"- Saldo destinado a ferramentas melhores: "
        f"R$ {acc['saldo_para_ferramentas_brl']:.2f}",
        f"- Último ciclo de pesquisa: {state['last_run_at'] or 'nunca'}",
    ]
    if state["idle_alert"]:
        lines.append(f"- ALERTA: {state['idle_alert']}")
    lines += ["", "## Experimentos"]
    experiments = store.experiments()
    if not experiments:
        lines.append("- nenhum ainda")
    for exp in experiments.values():
        metrics = exp.get("metrics") or {}
        metric_text = ", ".join(f"{k}={v}" for k, v in metrics.items()) or "sem métricas"
        lines.append(
            f"- [{exp.get('status')}] {exp['title']} (prazo {exp['deadline'][:10]}): "
            f"{metric_text}"
        )
        lines.append(f"  - hipótese: {exp['hypothesis']}")
        lines.append(f"  - matar se: {exp['kill_criterion']} | escalar se: {exp['scale_criterion']}")
    lines += ["", "## Últimas decisões de pesquisa"]
    for record in store.records("evaluation")[-10:]:
        lines.append(
            f"- {record['decision']} (score {record['score']}): {record['title']}"
        )
    return "\n".join(lines) + "\n"
