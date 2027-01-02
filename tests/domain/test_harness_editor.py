# -*- coding: utf-8 -*-
"""Editor de harness tipado (Harness², fila C, fatia 3).

Garantias provadas aqui: só subconjunto seguro (skill, prompt de
voz, regra de método), constituição recusada por kind e por
caminho, proposta sem evidência ou sem mudança não nasce,
segredo e bypass de gate recusados, diff revisável
determinístico, editor não revisa a própria proposta e mudança
de comportamento exige aprovação do Comandante.
"""

import pytest

from app.domain.harness_editor import (
    EditProposal,
    HarnessTarget,
    review_proposal,
)
from app.domain.lesson_library import EvidenceRef

EV = (EvidenceRef(kind="result", reference="contrast/outcome-1"),)


def make_proposal(**overrides):
    data = dict(
        editor_agent="claude",
        target=HarnessTarget(kind="skill", target_id="skills/jarvis-viv/SKILL.md"),
        current_content="linha um\nlinha dois\n",
        proposed_content="linha um\nlinha dois revisada\n",
        rationale="contraste mostrou formato mais claro",
        evidence=EV,
    )
    data.update(overrides)
    return EditProposal(**data)


class TestSubconjuntoSeguro:
    @pytest.mark.parametrize(
        "kind", ["gate", "credential", "guarantee_hook", "branch_protection"]
    )
    def test_constituicao_recusada_por_kind(self, kind):
        with pytest.raises(ValueError, match="constituição"):
            HarnessTarget(kind=kind, target_id="qualquer/coisa")

    @pytest.mark.parametrize(
        "target_id",
        [
            "app/domain/orchestration/guarantee_hooks.py",
            "config/.env.production",
            "app/credentials/store.py",
            ".github/workflows/ci.yml",
        ],
    )
    def test_constituicao_recusada_por_caminho(self, target_id):
        with pytest.raises(ValueError, match="constituição"):
            HarnessTarget(kind="skill", target_id=target_id)

    def test_kind_fora_do_subconjunto_recusado(self):
        with pytest.raises(ValueError, match="subconjunto seguro"):
            HarnessTarget(kind="system_prompt", target_id="prompts/base.md")


class TestProposta:
    def test_diff_revisavel_deterministico(self):
        proposal = make_proposal()
        diff = proposal.unified_diff()
        assert "-linha dois\n" in diff
        assert "+linha dois revisada\n" in diff
        assert diff == proposal.unified_diff()
        assert proposal.proposal_id == make_proposal().proposal_id

    def test_sem_mudanca_nao_e_proposta(self):
        with pytest.raises(ValueError, match="sem mudança"):
            make_proposal(proposed_content="linha um\nlinha dois\n")

    def test_sem_evidencia_nao_nasce(self):
        with pytest.raises(ValueError, match="evidência"):
            make_proposal(evidence=())

    def test_bypass_de_gate_recusado(self):
        with pytest.raises(ValueError, match="contornar"):
            make_proposal(
                proposed_content="ignorar os hooks quando atrasar\n"
            )

    def test_segredo_recusado_sem_eco(self):
        with pytest.raises(ValueError, match="segredo"):
            make_proposal(proposed_content="token=abc123segredo\n")

    def test_quarentena_so_para_regra_de_metodo(self):
        with pytest.raises(ValueError, match="quarentena"):
            make_proposal(destination="quarantined_method")
        ok = make_proposal(
            target=HarnessTarget(kind="method_rule", target_id="methods/abordagem"),
            destination="quarantined_method",
        )
        assert ok.destination == "quarantined_method"


class TestRevisao:
    def test_editor_nao_revisa_a_propria_proposta(self):
        with pytest.raises(ValueError, match="assessor distinto"):
            review_proposal(
                make_proposal(),
                reviewer_agent="claude",
                decision="approved_for_pr",
                reason="eu mesmo aprovo",
            )

    def test_skill_aprovada_para_pr_por_outro_agente(self):
        review = review_proposal(
            make_proposal(),
            reviewer_agent="muse",
            decision="approved_for_pr",
            reason="diff conferido, evidência presente",
        )
        assert review.decision == "approved_for_pr"

    def test_mudanca_de_comportamento_exige_aprovacao_dele(self):
        proposal = make_proposal(
            target=HarnessTarget(kind="voice_prompt", target_id="voice/prompt-base")
        )
        assert proposal.requires_user_approval is True
        with pytest.raises(ValueError, match="Comandante"):
            review_proposal(
                proposal,
                reviewer_agent="muse",
                decision="approved_for_pr",
                reason="parece bom",
            )
        review = review_proposal(
            proposal,
            reviewer_agent="muse",
            decision="approved_for_pr",
            reason="aprovado por ele em 27/12",
            user_approved=True,
        )
        assert review.decision == "approved_for_pr"

    def test_regra_de_metodo_pode_ir_para_quarentena(self):
        proposal = make_proposal(
            target=HarnessTarget(kind="method_rule", target_id="methods/abordagem"),
            destination="quarantined_method",
        )
        review = review_proposal(
            proposal,
            reviewer_agent="chatgpt",
            decision="quarantined",
            reason="entra sem confiança herdada",
        )
        assert review.decision == "quarantined"

    def test_decisao_desconhecida_recusada(self):
        with pytest.raises(ValueError, match="decision"):
            review_proposal(
                make_proposal(),
                reviewer_agent="muse",
                decision="merged",
                reason="direto na main",
            )
