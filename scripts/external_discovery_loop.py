#!/usr/bin/env python3
"""Run one external-discovery cycle and persist it in the registry issue.

Read-only against the outside world (GitHub Search API); the only write is
the tracking issue that holds the loop state and proposals.  Exits non-zero
when discovery is broken so the scheduled workflow fails loudly.
"""
from __future__ import annotations

import argparse
import json
import os
import sys
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from app.application.services.capability_progress import (  # noqa: E402
    eligible_missions,
    scan_evidence_ids,
    summarize,
    verification_queue,
)
from app.application.services.external_discovery import (  # noqa: E402
    ISSUE_TITLE,
    github_search_fetcher,
    parse_state_from_issue_body,
    render_issue_body,
    rotating_queries,
    run_cycle,
)


def _api(token: str, method: str, path: str, payload: dict | None = None) -> dict | list:
    request = urllib.request.Request(
        f"https://api.github.com{path}",
        method=method,
        data=json.dumps(payload).encode("utf-8") if payload is not None else None,
        headers={
            "Accept": "application/vnd.github+json",
            "User-Agent": "jarvis-external-discovery",
            "Authorization": f"Bearer {token}",
            "Content-Type": "application/json",
        },
    )
    with urllib.request.urlopen(request, timeout=30) as response:
        return json.loads(response.read().decode("utf-8"))


def find_registry_issue(token: str, repo: str) -> dict | None:
    issues = _api(token, "GET", f"/repos/{repo}/issues?state=open&per_page=100")
    for issue in issues if isinstance(issues, list) else []:
        if issue.get("title") == ISSUE_TITLE and "pull_request" not in issue:
            return issue
    return None


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", default=os.environ.get("GITHUB_REPOSITORY", ""))
    parser.add_argument("--max-new", type=int, default=5)
    parser.add_argument("--summary-file", default="")
    args = parser.parse_args()

    token = os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN") or ""
    if not token or not args.repo:
        print("GH_TOKEN/GITHUB_TOKEN e --repo são obrigatórios", file=sys.stderr)
        return 2

    issue = find_registry_issue(token, args.repo)
    state = parse_state_from_issue_body(issue.get("body") if issue else None)

    research_config = json.loads(
        (ROOT / "config" / "external_discovery.json").read_text(encoding="utf-8")
    )
    queries = rotating_queries(research_config, int(state.get("runs") or 0))
    new_state, evaluations, summary = run_cycle(
        state,
        github_search_fetcher(token),
        queries=queries,
        max_new_per_cycle=int(research_config.get("max_new_per_cycle") or args.max_new),
    )

    # Internal roadmap loop (CAP list): progress + eligible missions +
    # verification queue, recorded in the same registry/state.
    catalog = json.loads((ROOT / "data" / "capabilities.json").read_text(encoding="utf-8"))
    capabilities = catalog["capabilities"]
    roadmap = json.loads((ROOT / "data" / "roadmap_missions.json").read_text(encoding="utf-8"))
    blocked_ids = [
        mission["legacy_capability_id"]
        for mission in roadmap.get("missions", [])
        if mission.get("status") == "blocked" and mission.get("legacy_capability_id")
    ]
    module_ids = {
        f"objective:CAP-{path.stem.removeprefix('cap_')}"
        for path in (ROOT / "app" / "domain" / "capabilities").glob("cap_*.py")
    }
    tested_ids = scan_evidence_ids(
        path.read_text(encoding="utf-8", errors="ignore")
        for path in (ROOT / "tests").rglob("test_*.py")
    )
    progress = summarize(capabilities)
    missions = eligible_missions(capabilities, blocked_ids=blocked_ids)
    verify = verification_queue(
        capabilities, module_ids=module_ids, tested_ids=tested_ids
    )
    history = list(new_state.get("cap_progress_history", []))
    history.append({"at": new_state["last_run"], **progress})
    new_state["cap_progress_history"] = history[-90:]
    summary["cap_progress"] = progress
    summary["cap_eligible_missions"] = [m["capability_id"] for m in missions]
    summary["cap_verification_queue"] = [v["capability_id"] for v in verify]

    cap_lines = [
        "## Pesquisa deste ciclo",
        *[f"- `{query}`" for query in summary["queries"]],
        "",
        "## Roadmap interno (CAP-001..102)",
        f"- Progresso: {progress['complete']} complete, {progress['unverified']} unverified, "
        f"{progress['partial']} partial, {progress['pending']} pending, {progress['blocked']} blocked "
        f"(total {progress['total']})",
        "- Missões elegíveis agora (dependências satisfeitas, fora da blocked):",
    ]
    for mission in missions:
        gate = " [gate do usuário]" if mission["requires_user_gate"] else ""
        cap_lines.append(
            f"  - {mission['capability_id']} {mission['title']} "
            f"({mission['status']}, prioridade {mission['priority']}){gate}"
        )
    cap_lines.append("- Fila de verificação de evidência (unverified mais fracas primeiro):")
    for item in verify:
        cap_lines.append(
            f"  - {item['capability_id']} {item['title']} "
            f"(módulo: {'sim' if item['has_module'] else 'não'}, "
            f"teste: {'sim' if item['has_test_reference'] else 'não'})"
        )

    body = render_issue_body(
        new_state,
        evaluations,
        stale=summary["stale_previous_cycle"],
        extra_lines=cap_lines,
    )

    if issue:
        _api(token, "PATCH", f"/repos/{args.repo}/issues/{issue['number']}", {"body": body})
        summary["registry_issue"] = issue["number"]
    else:
        created = _api(
            token, "POST", f"/repos/{args.repo}/issues", {"title": ISSUE_TITLE, "body": body}
        )
        summary["registry_issue"] = created.get("number") if isinstance(created, dict) else None

    print(json.dumps(summary, ensure_ascii=False, sort_keys=True))
    if args.summary_file:
        Path(args.summary_file).write_text(
            json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8"
        )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
