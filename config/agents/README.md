# Declarative agent configs

Each agent is a validated YAML (or JSON) record, not code. The worker reads
the record for its `agent_id` at startup and builds its loop from it, so
changing an agent's role is a config edit plus a worker restart — no code
change, no redeploy.

## Fields (schema version 1)

| Field | Meaning |
|---|---|
| `version` | Must be `1`. |
| `agent_id` | Lowercase id (`[a-z0-9][a-z0-9._-]*`, max 64 chars). Must match the worker's `JARVIS_AGENT_ID`. |
| `name` | Display name; defaults to `agent_id`. |
| `instructions` | Role instructions appended to the worker's fixed safety scope. Never replaces that scope: the worker stays text-only. |
| `model` | Model slug (for example `gemini-2.5-flash`). Overrides `FREELLMAPI_MODEL`. |
| `provider` | Provider id (`gemini`, `groq`, `venice`, ...). Overrides `JARVIS_AGENT_MODEL_PROVIDER`. `unknown` means "keep environment resolution". |
| `workspace` | Declared working directory for the agent. Validated, but the current text-only worker does not chdir into it; it exists for the supervisor slice. |
| `owner` | Declared owner of the agent. Metadata only in this slice. |
| `permissions` | Intended grants, for the operator. The server-provisioned worker credential record remains the authority. |
| `skills` | Skill names (for example `jarvis-multi-agent-coordination`). Loaded as context, not executed as code. |
| `granted_tools` | Tools the worker claims locally (default `["text_reasoning"]`). The server overwrites this from the provisioned record at heartbeat. |

## Where the worker looks (in order)

1. The file named by `JARVIS_AGENT_CONFIG_FILE` (a missing file, or a file
   declaring another agent, is a startup error).
2. The directory named by `JARVIS_AGENT_CONFIG_DIR`
   (`<agent-id>.yaml`, `.yml` or `.json` inside it).
3. `~/.config/jarvis/agents/<agent-id>.yaml` (host-local override; the
   Termux convention — edit this file on the phone to change a role).
4. `<repo>/config/agents/<agent-id>.yaml` (shipped defaults; this directory).

When no file is found, the worker behaves exactly as before, from
environment variables only.

## Rules

- Never put credentials in a config file. Unknown fields are rejected, so
  `api_key`, `token`, `secret` and similar keys fail validation instead of
  being read. Keys and base URLs stay in environment variables.
- A local config can never widen server-side grants: eligibility and tool
  authorization are decided by the server-provisioned credential record
  and by the ToolDispatcher, not by this file.
- Editing a config requires a worker restart to take effect. Hot reload is
  a later slice, not this one.

See `example-agent.yaml` in this directory for a complete record, and
`app/multiagent/agent_config.py` for the validation and resolution rules.

## World Model memory tool

`intelligence.world_model.query_entity` and
`intelligence.world_model.get_snapshot` (capability
`intelligence.world_model.read`) expose the scoped World Model memory
to agents through the ToolDispatcher: active projections with
provenance and declared confidence, read-only. Arguments carry no
principal or scope; the host issues the trusted context from
server-side configuration (`JARVIS_WORLD_MODEL_QUERY_PRINCIPAL_ID` and
`JARVIS_WORLD_MODEL_QUERY_SOURCES`, plus optional scope/policy
overrides — see
`app/adapters/infrastructure/intelligence/world_model_query_adapter.py`).
Without that host grant the tool fails closed. Granting an agent means
adding the capability to its server-side principal grants (and, for
pipeline steps, the tool_id to `granted_tools`); the text-only mini
worker does not execute dispatcher tools, so listing it there alone
grants nothing.
