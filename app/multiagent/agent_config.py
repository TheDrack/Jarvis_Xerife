"""Declarative per-agent configuration (OpenBot P0, slice 1).

An agent is a validated record, not code: id, name, instructions, model,
provider, workspace, owner, permissions, skills and granted tools. The worker
reads the record at startup and instantiates its loop from it, so changing an
agent's role is a config edit plus a worker restart -- no code change, no
redeploy.

Security boundaries (do not weaken):

- The file must never contain credentials. Unknown fields are rejected, so
  ``api_key``/``token``/``secret``/``password`` keys fail validation instead
  of being read. Provider keys and base URLs stay in environment variables.
- ``granted_tools``/``permissions`` are a local declaration of what the
  worker claims. Scheduler eligibility and tool authorization stay
  server-side: the heartbeat payload is overwritten from the
  server-provisioned worker credential record, and the ToolDispatcher still
  requires an authorization decision per call. A local config can never
  widen server-side grants.
- The config is read once at worker startup. Editing the file requires a
  worker restart to take effect; hot reload is out of scope for this slice.
- ``workspace`` and ``owner`` are declared and validated here, but the
  current text-only worker does not chdir into a workspace or enforce an
  owner locally. They exist for the supervisor slice (one agent, one
  workspace directory) and for operator visibility; they must not be read
  as an enforcement boundary until that slice lands.
"""
from __future__ import annotations

import json
import os
import re
from collections.abc import Mapping
from pathlib import Path
from typing import Any

import yaml
from pydantic import BaseModel, ConfigDict, field_validator, model_validator

CONFIG_FILE_ENV_VAR = "JARVIS_AGENT_CONFIG_FILE"
CONFIG_DIR_ENV_VAR = "JARVIS_AGENT_CONFIG_DIR"
_CONFIG_SUFFIXES = (".yaml", ".yml", ".json")
_AGENT_ID_PATTERN = re.compile(r"[a-z0-9][a-z0-9._-]*")
_MAX_AGENT_ID_LENGTH = 64


def _normalize_labels(values: Any) -> tuple[str, ...]:
    """Normalize a label list: reject scalar strings, empty items, dedupe."""
    if values is None:
        return ()
    if isinstance(values, (str, bytes)):
        raise ValueError("must be a list of non-empty strings, not a string")
    try:
        items = tuple(values)
    except TypeError as exc:
        raise ValueError("must be a list of non-empty strings") from exc
    normalized: list[str] = []
    for item in items:
        if not isinstance(item, str) or not item.strip():
            raise ValueError("must contain only non-empty strings")
        label = item.strip()
        if label not in normalized:
            normalized.append(label)
    return tuple(normalized)


class AgentConfig(BaseModel):
    """One agent as a validated declarative record.

    ``permissions`` describes the intended grants for the operator; the
    server-provisioned worker credential record remains the authority for
    what the agent may actually do.
    """

    model_config = ConfigDict(extra="forbid", frozen=True)

    version: int = 1
    agent_id: str
    name: str = ""
    instructions: str = ""
    model: str | None = None
    provider: str = "unknown"
    workspace: str | None = None
    owner: str | None = None
    permissions: tuple[str, ...] = ()
    skills: tuple[str, ...] = ()
    granted_tools: tuple[str, ...] = ("text_reasoning",)

    @field_validator("version")
    @classmethod
    def _validate_version(cls, value: int) -> int:
        if value != 1:
            raise ValueError("only agent config version 1 is supported")
        return value

    @field_validator("agent_id", mode="before")
    @classmethod
    def _validate_agent_id(cls, value: Any) -> str:
        if not isinstance(value, str) or not value.strip():
            raise ValueError("agent_id must be a non-empty string")
        agent_id = value.strip()
        if len(agent_id) > _MAX_AGENT_ID_LENGTH or not _AGENT_ID_PATTERN.fullmatch(agent_id):
            raise ValueError(
                "agent_id must be lowercase alphanumeric with . _ - separators "
                f"(max {_MAX_AGENT_ID_LENGTH} characters)"
            )
        return agent_id

    @field_validator("name", "instructions", mode="before")
    @classmethod
    def _validate_text(cls, value: Any) -> str:
        if value is None:
            return ""
        if not isinstance(value, str):
            raise ValueError("must be a string")
        return value.strip()

    @field_validator("model", "workspace", "owner", mode="before")
    @classmethod
    def _validate_optional_text(cls, value: Any) -> str | None:
        if value is None:
            return None
        if not isinstance(value, str):
            raise ValueError("must be a string or null")
        return value.strip() or None

    @field_validator("provider", mode="before")
    @classmethod
    def _validate_provider(cls, value: Any) -> str:
        if not isinstance(value, str) or not value.strip():
            raise ValueError("provider must be a non-empty string")
        return value.strip().lower()

    @field_validator("permissions", "skills", "granted_tools", mode="before")
    @classmethod
    def _validate_labels(cls, value: Any) -> tuple[str, ...]:
        return _normalize_labels(value)

    @model_validator(mode="after")
    def _default_name(self) -> AgentConfig:
        if not self.name:
            object.__setattr__(self, "name", self.agent_id)
        return self


def _parse_config_text(text: str, path: Path) -> dict[str, Any]:
    """Parse YAML/JSON config text; the top level must be a mapping."""
    if path.suffix == ".json":
        try:
            data = json.loads(text)
        except ValueError as exc:
            raise ValueError(f"agent config {path} is not valid JSON: {exc}") from exc
    elif path.suffix in {".yaml", ".yml"}:
        try:
            data = yaml.safe_load(text)
        except yaml.YAMLError as exc:
            raise ValueError(f"agent config {path} is not valid YAML: {exc}") from exc
    else:
        raise ValueError(f"agent config {path} must use .yaml, .yml or .json")
    if not isinstance(data, Mapping):
        raise ValueError(f"agent config {path} must contain a top-level mapping")
    return dict(data)


def load_agent_config(path: str | os.PathLike[str]) -> AgentConfig:
    """Load and validate one agent config file (YAML or JSON)."""
    config_path = Path(path)
    return AgentConfig.model_validate(_parse_config_text(config_path.read_text(encoding="utf-8"), config_path))


def load_agent_configs(directory: str | os.PathLike[str]) -> dict[str, AgentConfig]:
    """Load every agent config in a directory; duplicate ids are an error."""
    config_dir = Path(directory)
    if not config_dir.is_dir():
        raise ValueError(f"agent config directory {config_dir} does not exist")
    configs: dict[str, AgentConfig] = {}
    for path in sorted(config_dir.iterdir()):
        if path.suffix not in _CONFIG_SUFFIXES or not path.is_file():
            continue
        config = load_agent_config(path)
        if config.agent_id in configs:
            raise ValueError(
                f"duplicate agent_id {config.agent_id!r} in agent config directory {config_dir}"
            )
        configs[config.agent_id] = config
    return configs


def _find_in_directory(agent_id: str, directory: Path) -> Path | None:
    """Return the config file for one agent inside a directory, if present."""
    for suffix in _CONFIG_SUFFIXES:
        candidate = directory / f"{agent_id}{suffix}"
        if candidate.is_file():
            return candidate
    return None


def _default_repo_root() -> Path:
    return Path(__file__).resolve().parents[2]


def resolve_agent_config(
    agent_id: str,
    *,
    config_file: str | os.PathLike[str] | None = None,
    config_dir: str | os.PathLike[str] | None = None,
    repo_root: Path | None = None,
    env: Mapping[str, str] | None = None,
) -> AgentConfig | None:
    """Find one agent's declarative config, or return None when absent.

    Resolution order: explicit file (``JARVIS_AGENT_CONFIG_FILE``), explicit
    directory (``JARVIS_AGENT_CONFIG_DIR``), the host-local
    ``~/.config/jarvis/agents/`` directory, then ``<repo>/config/agents/``.
    An explicitly named file that is missing, or that declares a different
    agent, is a misconfiguration and raises instead of falling through.
    """
    settings = os.environ if env is None else env
    explicit_file = config_file if config_file is not None else settings.get(CONFIG_FILE_ENV_VAR, "")
    if isinstance(explicit_file, (str, os.PathLike)) and str(explicit_file).strip():
        file_path = Path(explicit_file)
        if not file_path.is_file():
            raise FileNotFoundError(f"agent config file {file_path} does not exist")
        config = load_agent_config(file_path)
        if config.agent_id != agent_id:
            raise ValueError(
                f"agent config {file_path} declares agent_id {config.agent_id!r}, "
                f"not {agent_id!r}"
            )
        return config

    explicit_dir = config_dir if config_dir is not None else settings.get(CONFIG_DIR_ENV_VAR, "")
    search_dirs: list[Path] = []
    if isinstance(explicit_dir, (str, os.PathLike)) and str(explicit_dir).strip():
        dir_path = Path(explicit_dir)
        if not dir_path.is_dir():
            raise ValueError(f"agent config directory {dir_path} does not exist")
        search_dirs.append(dir_path)
    search_dirs.append(Path.home() / ".config" / "jarvis" / "agents")
    search_dirs.append((repo_root or _default_repo_root()) / "config" / "agents")

    for directory in search_dirs:
        found = _find_in_directory(agent_id, directory)
        if found is not None:
            return load_agent_config(found)
    return None
