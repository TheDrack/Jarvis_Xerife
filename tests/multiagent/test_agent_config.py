from __future__ import annotations

import pytest
from pydantic import ValidationError

from app.application.ports.model_runtime import ModelInvocationResult
from app.multiagent.agent_config import (
    AgentConfig,
    load_agent_config,
    load_agent_configs,
    resolve_agent_config,
)
from app.multiagent.freellmapi_client import FreeLLMAPIClient
from app.multiagent.freellmapi_handler import FreeLLMAgentHandler
from app.multiagent.transport import AgentMessage


def test_agent_config_minimal_defaults():
    config = AgentConfig(agent_id="mini-1")

    assert config.version == 1
    assert config.name == "mini-1"
    assert config.instructions == ""
    assert config.model is None
    assert config.provider == "unknown"
    assert config.workspace is None
    assert config.owner is None
    assert config.permissions == ()
    assert config.skills == ()
    assert config.granted_tools == ("text_reasoning",)


def test_agent_config_full_record():
    config = AgentConfig(
        agent_id="jarvis-termux-mini-1",
        name="Termux mini",
        instructions="Summarize briefly.",
        model="gemini-2.5-flash",
        provider="Gemini",
        workspace="~/agents/jarvis-termux-mini-1",
        owner="thedrackjesus",
        permissions=["text_reasoning", "agent_message.publish"],
        skills=["jarvis-multi-agent-coordination", "jarvis-multi-agent-coordination"],
        granted_tools=["text_reasoning"],
    )

    assert config.name == "Termux mini"
    assert config.instructions == "Summarize briefly."
    assert config.model == "gemini-2.5-flash"
    assert config.provider == "gemini"
    assert config.workspace == "~/agents/jarvis-termux-mini-1"
    assert config.owner == "thedrackjesus"
    assert config.permissions == ("text_reasoning", "agent_message.publish")
    assert config.skills == ("jarvis-multi-agent-coordination",)


def test_agent_config_rejects_unknown_fields():
    with pytest.raises(ValidationError, match="api_key"):
        AgentConfig(agent_id="mini-1", api_key="must-never-be-here")
    with pytest.raises(ValidationError, match="token"):
        AgentConfig(agent_id="mini-1", token="must-never-be-here")


@pytest.mark.parametrize("bad_id", ["", "Mini-1", "mini 1", "---", "a" * 65])
def test_agent_config_rejects_bad_agent_ids(bad_id):
    with pytest.raises(ValidationError, match="agent_id"):
        AgentConfig(agent_id=bad_id)


def test_agent_config_rejects_unsupported_version():
    with pytest.raises(ValidationError, match="version"):
        AgentConfig(agent_id="mini-1", version=2)


@pytest.mark.parametrize(
    "field,value",
    [
        ("granted_tools", "text_reasoning"),
        ("skills", ["ok", ""]),
        ("permissions", [123]),
    ],
)
def test_agent_config_rejects_bad_label_lists(field, value):
    with pytest.raises(ValidationError):
        AgentConfig(agent_id="mini-1", **{field: value})


def test_agent_config_allows_explicit_empty_tool_list():
    config = AgentConfig(agent_id="mini-1", granted_tools=[])
    assert config.granted_tools == ()


def test_load_agent_config_yaml_and_json(tmp_path):
    yaml_path = tmp_path / "mini-1.yaml"
    yaml_path.write_text(
        "agent_id: mini-1\nname: Mini One\nprovider: gemini\nmodel: gemini-2.5-flash\n",
        encoding="utf-8",
    )
    json_path = tmp_path / "mini-1.json"
    json_path.write_text(
        '{"agent_id": "mini-1", "name": "Mini One", "provider": "gemini", '
        '"model": "gemini-2.5-flash"}',
        encoding="utf-8",
    )

    from_yaml = load_agent_config(yaml_path)
    from_json = load_agent_config(json_path)
    assert from_yaml == from_json
    assert from_yaml.provider == "gemini"
    assert from_yaml.model == "gemini-2.5-flash"


def test_load_agent_config_rejects_missing_file(tmp_path):
    with pytest.raises(FileNotFoundError):
        load_agent_config(tmp_path / "nope.yaml")


def test_load_agent_config_rejects_bad_suffix(tmp_path):
    path = tmp_path / "mini-1.txt"
    path.write_text("agent_id: mini-1\n", encoding="utf-8")
    with pytest.raises(ValueError, match="yaml"):
        load_agent_config(path)


def test_load_agent_config_rejects_non_mapping_and_invalid_yaml(tmp_path):
    list_path = tmp_path / "list.yaml"
    list_path.write_text("- a\n- b\n", encoding="utf-8")
    with pytest.raises(ValueError, match="top-level mapping"):
        load_agent_config(list_path)

    broken_path = tmp_path / "broken.yaml"
    broken_path.write_text("agent_id: [unclosed\n", encoding="utf-8")
    with pytest.raises(ValueError, match="valid YAML"):
        load_agent_config(broken_path)

    empty_path = tmp_path / "empty.yaml"
    empty_path.write_text("", encoding="utf-8")
    with pytest.raises(ValueError, match="top-level mapping"):
        load_agent_config(empty_path)


def test_load_agent_configs_loads_directory_and_rejects_duplicates(tmp_path):
    (tmp_path / "a.yaml").write_text("agent_id: agent-a\n", encoding="utf-8")
    (tmp_path / "b.json").write_text('{"agent_id": "agent-b"}', encoding="utf-8")
    (tmp_path / "notes.txt").write_text("ignored", encoding="utf-8")

    configs = load_agent_configs(tmp_path)
    assert sorted(configs) == ["agent-a", "agent-b"]

    (tmp_path / "dup.yml").write_text("agent_id: agent-a\n", encoding="utf-8")
    with pytest.raises(ValueError, match="duplicate agent_id"):
        load_agent_configs(tmp_path)


def test_resolve_agent_config_prefers_explicit_file(monkeypatch, tmp_path):
    config_path = tmp_path / "custom.yaml"
    config_path.write_text("agent_id: mini-1\nprovider: gemini\n", encoding="utf-8")
    monkeypatch.setenv("JARVIS_AGENT_CONFIG_FILE", str(config_path))
    monkeypatch.setenv("HOME", str(tmp_path))

    config = resolve_agent_config("mini-1", repo_root=tmp_path)
    assert config is not None
    assert config.provider == "gemini"


def test_resolve_agent_config_explicit_file_must_exist_and_match(monkeypatch, tmp_path):
    monkeypatch.setenv("JARVIS_AGENT_CONFIG_FILE", str(tmp_path / "missing.yaml"))
    monkeypatch.setenv("HOME", str(tmp_path))
    with pytest.raises(FileNotFoundError):
        resolve_agent_config("mini-1", repo_root=tmp_path)

    other_path = tmp_path / "other.yaml"
    other_path.write_text("agent_id: someone-else\n", encoding="utf-8")
    monkeypatch.setenv("JARVIS_AGENT_CONFIG_FILE", str(other_path))
    with pytest.raises(ValueError, match="declares agent_id"):
        resolve_agent_config("mini-1", repo_root=tmp_path)


def test_resolve_agent_config_uses_explicit_dir(monkeypatch, tmp_path):
    config_dir = tmp_path / "agents.d"
    config_dir.mkdir()
    (config_dir / "mini-1.yaml").write_text("agent_id: mini-1\nmodel: groq-model\n", encoding="utf-8")
    monkeypatch.setenv("JARVIS_AGENT_CONFIG_DIR", str(config_dir))
    monkeypatch.setenv("HOME", str(tmp_path))

    config = resolve_agent_config("mini-1", repo_root=tmp_path)
    assert config is not None
    assert config.model == "groq-model"


def test_resolve_agent_config_rejects_explicit_dir_that_is_a_file(monkeypatch, tmp_path):
    file_path = tmp_path / "not-a-dir.yaml"
    file_path.write_text("agent_id: mini-1\n", encoding="utf-8")
    monkeypatch.setenv("JARVIS_AGENT_CONFIG_DIR", str(file_path))
    monkeypatch.setenv("HOME", str(tmp_path))
    with pytest.raises(ValueError, match="does not exist"):
        resolve_agent_config("mini-1", repo_root=tmp_path)


def test_resolve_agent_config_falls_back_to_repo_config_dir(monkeypatch, tmp_path):
    repo_agents = tmp_path / "config" / "agents"
    repo_agents.mkdir(parents=True)
    (repo_agents / "mini-1.yaml").write_text("agent_id: mini-1\nprovider: venice\n", encoding="utf-8")
    monkeypatch.setenv("HOME", str(tmp_path))

    config = resolve_agent_config("mini-1", repo_root=tmp_path, env={})
    assert config is not None
    assert config.provider == "venice"


def test_resolve_agent_config_returns_none_when_absent(monkeypatch, tmp_path):
    monkeypatch.setenv("HOME", str(tmp_path))
    assert resolve_agent_config("mini-1", repo_root=tmp_path, env={}) is None


class FakeRuntime:
    supports_cancellation = False

    def __init__(self):
        self.requests = []

    def invoke(self, request):
        self.requests.append(request)
        return ModelInvocationResult(
            provider_id="gemini", model_id="gemini-2.5-flash", content="ok"
        )

    def cancel(self, request_id):
        return False


def _request_message():
    return AgentMessage.create(
        task_id="task-1",
        sender_id="leader",
        recipient_id="mini-1",
        kind="request",
        payload={"objective": "Summarize these findings"},
    )


def test_handler_appends_role_instructions_to_fixed_safety_scope():
    runtime = FakeRuntime()
    handler = FreeLLMAgentHandler(runtime, role_instructions="You are the triage agent.")

    handler(_request_message())

    system = runtime.requests[0].messages[0]
    assert system.role == "system"
    assert system.content.startswith("You are a scoped Jarvis mini-agent.")
    assert "no tool execution" in system.content
    assert "Agent role instructions:\nYou are the triage agent." in system.content


def test_handler_without_role_instructions_keeps_base_prompt_only():
    runtime = FakeRuntime()
    handler = FreeLLMAgentHandler(runtime)

    handler(_request_message())

    system = runtime.requests[0].messages[0]
    assert "no tool execution" in system.content
    assert "Agent role instructions" not in system.content


def test_client_from_env_model_override_wins_over_env(monkeypatch):
    monkeypatch.setenv("JARVIS_AGENT_MODEL_PROVIDER", "groq")
    monkeypatch.setenv("GROQ_API_KEY", "groq-key")
    monkeypatch.setenv("FREELLMAPI_MODEL", "env-model")

    client = FreeLLMAPIClient.from_env(agent_id="mini-1", model_override="cfg-model")
    assert client.model == "cfg-model"
    assert client.base_url == "https://api.groq.com/openai/v1"


def test_client_from_env_provider_override_wins_over_env(monkeypatch):
    monkeypatch.setenv("JARVIS_AGENT_MODEL_PROVIDER", "groq")
    monkeypatch.setenv("GROQ_API_KEY", "groq-key")
    monkeypatch.setenv("VENICE_API_KEY", "venice-key")
    monkeypatch.delenv("FREELLMAPI_API_KEY", raising=False)

    client = FreeLLMAPIClient.from_env(agent_id="mini-1", provider_override="venice")
    assert client.base_url == "https://api.venice.ai/api/v1"
    assert client.model == "venice-uncensored-1-2"


def test_client_from_env_ignores_unknown_provider_override(monkeypatch):
    monkeypatch.setenv("JARVIS_AGENT_MODEL_PROVIDER", "groq")
    monkeypatch.setenv("GROQ_API_KEY", "groq-key")

    client = FreeLLMAPIClient.from_env(agent_id="mini-1", provider_override="unknown")
    assert client.base_url == "https://api.groq.com/openai/v1"
