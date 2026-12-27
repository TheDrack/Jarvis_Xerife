"""AI efficiency slice: mini-agent world-model capability + eligibility."""
from app.adapters.infrastructure.agent_worker_credentials import (
    SUPPORTED_WORKER_CAPABILITIES,
    WORLD_MODEL_READ_CAPABILITY,
)
from app.multiagent.contracts import AgentProfile, TaskSpec
from app.multiagent.scheduler import CostBenefitScheduler, NoEligibleAgentError
import pytest


def test_world_model_read_is_provisionable():
    assert WORLD_MODEL_READ_CAPABILITY == "intelligence.world_model.read"
    assert WORLD_MODEL_READ_CAPABILITY in SUPPORTED_WORKER_CAPABILITIES


def test_repository_read_stays_unadvertised_without_executor():
    # Docs de auditoria: nunca anunciar sem executor read-only testado.
    assert "repository_read" not in SUPPORTED_WORKER_CAPABILITIES
    assert "production_read" not in SUPPORTED_WORKER_CAPABILITIES


def test_mini_agent_with_grant_is_eligible_for_world_model_task():
    mini = AgentProfile(
        agent_id="mini-1",
        available_tools=("text_reasoning", WORLD_MODEL_READ_CAPABILITY),
    )
    task = TaskSpec(
        task_id="wm-1",
        objective="consultar memoria do mundo",
        required_tools=(WORLD_MODEL_READ_CAPABILITY,),
    )
    a = CostBenefitScheduler().choose(task, [mini], leader_id="muse")
    assert a.assigned_agent_id == "mini-1"


def test_mini_agent_without_grant_is_not_eligible():
    mini = AgentProfile(agent_id="mini-1", available_tools=("text_reasoning",))
    task = TaskSpec(
        task_id="wm-1",
        objective="consultar memoria do mundo",
        required_tools=(WORLD_MODEL_READ_CAPABILITY,),
    )
    with pytest.raises(NoEligibleAgentError):
        CostBenefitScheduler().choose(task, [mini], leader_id="muse")
