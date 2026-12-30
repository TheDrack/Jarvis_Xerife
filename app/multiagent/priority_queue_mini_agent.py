"""HTTP worker that pulls the shared priority queue and runs FreeLLMAPI mini-agents."""
from __future__ import annotations

import json
import logging
import os
import threading
import time
from collections.abc import Callable, Mapping
from typing import Any
from urllib.parse import urlparse

import httpx

from app.adapters.infrastructure.agent_worker_credentials import worker_token_env_name

from .agent_config import AgentConfig, resolve_agent_config
from .freellmapi_client import FreeLLMAPIClient, configured_provider_id
from .mini_tool_bridge import (
    EXECUTOR_TOOLS,
    MiniToolBridgeHandler,
    advertised_tools,
    bridge_enabled,
)
from .model_runtime_factory import (
    create_registered_android_app_handler,
    create_registered_model_handler,
)
from .remote_inference_client import RemoteInferenceHandler
from .transport import AgentMessage
from .worker_env import worker_env_value

logger = logging.getLogger(__name__)


def _context_from_task(task: Mapping[str, Any]) -> Any:
    """Payload context for a claimed task.

    The real queue has no ``context`` column: ``EnqueueTaskRequest``
    carries no such field and ``claim_next`` returns task columns only,
    so a claimed task never arrives with ``context``. The structured
    ``tool_call`` a tool task needs travels in ``constraints`` instead
    (``list[Any]`` on enqueue, ``jsonb`` in the table). When ``context``
    is empty, derive it from the first constraint that is a mapping
    carrying ``tool_call``, serialized as the JSON context the tool
    bridge parses. Anything else leaves the context empty and the
    bridge refuses the tool task as before.
    """
    context = task.get("context")
    if context:
        return context
    constraints = task.get("constraints")
    if isinstance(constraints, (list, tuple)):
        for item in constraints:
            if isinstance(item, Mapping) and "tool_call" in item:
                try:
                    return json.dumps({"tool_call": item["tool_call"]})
                except (TypeError, ValueError):
                    return ""
    return context or ""


class TaskQueueHTTPError(RuntimeError):
    """Sanitized HTTP failure that preserves the status for lease policy."""

    def __init__(self, status_code: int, path: str) -> None:
        self.status_code = status_code
        super().__init__(f"Jarvis task API returned HTTP {status_code} ({path}).")


class TaskQueueUnavailableError(RuntimeError):
    """Transport failure reaching the task API (suspended/sleeping host, DNS...).

    Distinct from an HTTP error response so the worker loop can back off
    for minutes instead of hammering a host that is down on purpose
    (Render on demand, ADR-020).
    """


def resolve_task_queue_api_base_url(configured: str | None = None) -> str:
    """Resolve the queue API base URL, preferring localhost when co-located.

    Workers started inside the API process on Render used to call the
    service's own public URL, paying public bandwidth (and a TLS
    handshake per poll) to talk to themselves. When this process is the
    Render service (``RENDER_EXTERNAL_URL`` is set by Render) and the
    configured URL points at that same host -- or no URL is configured
    at all -- talk to ``127.0.0.1:$PORT`` instead. External workers
    (VM, Termux) have no ``RENDER_EXTERNAL_URL`` and keep the configured
    public URL untouched.
    """
    if configured is None:
        configured = os.getenv("JARVIS_TASK_QUEUE_API_URL", "")
    configured = configured.strip().rstrip("/")
    render_external = os.getenv("RENDER_EXTERNAL_URL", "").strip()
    port_raw = os.getenv("PORT", "").strip()
    if not render_external or not port_raw:
        return configured
    try:
        port = int(port_raw)
    except ValueError:
        return configured
    if not 1 <= port <= 65535:
        return configured
    render_host = urlparse(render_external).hostname
    if not render_host:
        return configured
    if configured:
        parsed = urlparse(configured)
        if (parsed.hostname or "").lower() != render_host.lower():
            return configured
        path = parsed.path.rstrip("/")
    else:
        path = ""
    local_url = f"http://127.0.0.1:{port}{path}"
    if local_url != configured:
        logger.info(
            "Task queue worker is co-located with the API; using %s "
            "instead of the public URL (Render on demand, ADR-020)",
            local_url,
        )
    return local_url


class PriorityQueueMiniAgent:
    """Poll the authenticated Jarvis task API and execute claimed tasks.

    Text tasks go to the text handler. Executor capabilities (World Model
    read) are advertised and executed only with the tool bridge flag on;
    without it they stay in the queue for another eligible agent.
    """

    def __init__(
        self,
        *,
        api_base_url: str,
        api_token: str = "",
        worker_token: str,
        agent_id: str,
        handler: Callable[[AgentMessage], Mapping[str, Any]],
        lease_seconds: int = 90,
        username: str | None = None,
        password: str | None = None,
        remote_inference: bool = False,
        client: httpx.Client | None = None,
        provider_id: str = "unknown",
        available_tools: tuple[str, ...] | list[str] = ("text_reasoning",),
        agent_config: AgentConfig | None = None,
        tool_bridge_enabled: bool = False,
        tool_dispatcher: Any = None,
        tool_adapter: Any = None,
    ) -> None:
        if not api_base_url.strip() or not agent_id.strip() or not worker_token.strip():
            raise ValueError("api_base_url, agent_id, and worker_token are required")
        if not 10 <= lease_seconds <= 3600:
            raise ValueError("lease_seconds must be between 10 and 3600")
        if not isinstance(provider_id, str) or not provider_id.strip():
            raise ValueError("provider_id must be a non-empty string")
        if isinstance(available_tools, (str, bytes)):
            raise ValueError("available_tools must be an iterable of strings, not a string")
        normalized_tools = tuple(available_tools)
        if any(not isinstance(tool, str) or not tool.strip() for tool in normalized_tools):
            raise ValueError("available_tools must contain only non-empty strings")
        self.api_base_url = api_base_url.rstrip("/")
        self.api_token = api_token
        self.worker_token = worker_token
        self.username = username
        self.password = password
        self.remote_inference = bool(remote_inference)
        self.agent_id = agent_id
        self._provider_handler = handler
        granted_tools = tuple(tool.strip() for tool in normalized_tools)
        self.tool_bridge_enabled = bool(tool_bridge_enabled)
        # Executor capabilities are advertised only with the bridge on:
        # a grant without an executor must not make this mini eligible
        # for a tool task it cannot execute.
        # Wrap only when an executor capability is in play; a pure text
        # mini keeps its handler exactly as before.
        if self.tool_bridge_enabled or set(granted_tools) & set(EXECUTOR_TOOLS):
            self.handler = MiniToolBridgeHandler(
                text_handler=handler,
                agent_id=agent_id,
                granted_tools=granted_tools,
                enabled=self.tool_bridge_enabled,
                dispatcher=tool_dispatcher,
                adapter=tool_adapter,
            )
        else:
            self.handler = handler
        self.lease_seconds = lease_seconds
        # One persistent HTTP client per worker, created lazily and
        # reused across polls so idle cycles reuse the connection
        # instead of paying a TLS handshake per cycle (ADR-020).
        # An injected client stays owned by the caller.
        self._client = client
        self._owns_client = client is None
        self._client_lock = threading.Lock()
        self._closed = False
        # Local advertisement only. The server overwrites model_provider and
        # available_tools from the provisioned worker credential record at
        # heartbeat, so a local config can never widen server-side grants.
        self.provider_id = provider_id.strip().lower()
        self.available_tools = advertised_tools(
            granted_tools, enabled=self.tool_bridge_enabled
        )
        self.agent_config = agent_config

    def close(self) -> None:
        """Release provider and OAuth resources once the worker is stopping."""
        if self._closed:
            return
        self._closed = True
        if self._owns_client and self._client is not None:
            self._client.close()
            self._client = None
        close_handler = getattr(self._provider_handler, "close", None)
        if callable(close_handler):
            close_handler()

    def _get_client(self) -> httpx.Client:
        """Return the worker's persistent client, creating it once."""
        if self._client is None:
            with self._client_lock:
                if self._client is None:
                    self._client = httpx.Client(
                        timeout=15.0,
                        limits=httpx.Limits(
                            max_connections=4,
                            max_keepalive_connections=2,
                            # Outlive the longest idle poll wait (60s by
                            # default) so the connection is still warm
                            # on the next cycle.
                            keepalive_expiry=180.0,
                        ),
                    )
        return self._client

    @classmethod
    def from_env(
        cls,
        agent_id: str | None = None,
        worker_token: str | None = None,
    ) -> PriorityQueueMiniAgent:
        agent_id = (agent_id or os.getenv("JARVIS_AGENT_ID", "mini-freellmapi-1")).strip()
        api_token = os.getenv("JARVIS_TASK_QUEUE_API_TOKEN", "").strip()
        api_base_url = resolve_task_queue_api_base_url()
        username = os.getenv("JARVIS_TASK_QUEUE_USERNAME", "").strip() or None
        password = os.getenv("JARVIS_TASK_QUEUE_PASSWORD", "") or None
        remote_inference = (
            worker_env_value("JARVIS_AGENT_REMOTE_INFERENCE", agent_id, "false").strip().lower()
            in {"1", "true", "yes", "on"}
        )
        if worker_token is None:
            specific_token = os.getenv(worker_token_env_name(agent_id), "").strip()
            try:
                configured_slots = max(1, min(8, int(os.getenv("JARVIS_MINI_AGENT_WORKERS", "1"))))
            except ValueError:
                configured_slots = 1
            global_token = os.getenv("JARVIS_TASK_QUEUE_WORKER_TOKEN", "").strip()
            worker_token = specific_token or (global_token if configured_slots == 1 else "")
        if not api_base_url:
            raise RuntimeError("Set JARVIS_TASK_QUEUE_API_URL.")
        if not worker_token:
            raise RuntimeError("Set JARVIS_TASK_QUEUE_WORKER_TOKEN for this agent identity.")
        provider_id = worker_env_value("JARVIS_AGENT_MODEL_PROVIDER", agent_id).strip().lower()
        # A declarative agent config (when present) is authoritative for the
        # worker's local role: provider, model and granted tools. Environment
        # keeps working exactly as before when no config file is found.
        config = resolve_agent_config(agent_id)
        if config is not None:
            logger.info(
                "Loaded declarative agent config for %s (provider=%s, model=%s)",
                agent_id,
                config.provider,
                config.model or "default",
            )
            if config.provider != "unknown":
                provider_id = config.provider
        if remote_inference:
            handler = RemoteInferenceHandler(
                api_base_url=api_base_url,
                worker_token=worker_token,
                agent_id=agent_id,
                timeout_seconds=float(
                    worker_env_value("JARVIS_AGENT_REMOTE_INFERENCE_TIMEOUT", agent_id, "55")
                ),
            )
        else:
            provider_id = provider_id or configured_provider_id(agent_id)
            if provider_id.startswith("android_app:"):
                handler = create_registered_android_app_handler(provider_id=provider_id)
            else:
                handler = create_registered_model_handler(
                    FreeLLMAPIClient.from_env(
                        agent_id=agent_id,
                        provider_override=provider_id if provider_id != "unknown" else None,
                        model_override=config.model if config is not None else None,
                    ),
                    provider_id=provider_id,
                    role_instructions=config.instructions if config is not None else None,
                )
        return cls(
            api_base_url=api_base_url,
            api_token=api_token,
            worker_token=worker_token,
            username=username,
            password=password,
            agent_id=agent_id,
            handler=handler,
            remote_inference=remote_inference,
            lease_seconds=int(os.getenv("JARVIS_TASK_QUEUE_LEASE_SECONDS", "90")),
            provider_id="remote" if remote_inference else provider_id,
            available_tools=list(config.granted_tools) if config is not None else ["text_reasoning"],
            agent_config=config,
            tool_bridge_enabled=bridge_enabled(),
        )

    def run_once(self) -> dict[str, Any] | None:
        """Heartbeat and claim one highest-priority eligible task, or return None."""
        client = self._get_client()
        headers = {
            "X-Jarvis-Worker-Token": self.worker_token,
            "Content-Type": "application/json",
            "Accept": "application/json",
        }
        if self.api_token:
            headers["Authorization"] = f"Bearer {self.api_token}"
        if not self.api_token and self.username and self.password:
            self._login(client, headers)
        self._post(client, "/v1/agents/heartbeat", headers, {
            "agent_id": self.agent_id,
            "runtime_version": "jarvis-freellmapi-mini/1",
            "environment": os.getenv("JARVIS_AGENT_ENVIRONMENT", "local").strip() or "local",
            "model_provider": self.provider_id,
            "available_tools": list(self.available_tools),
            "status": "available",
            "concurrency_limit": 1,
        })
        claimed = self._post(client, "/v1/agent-tasks/claim-next", headers, {
            "agent_id": self.agent_id,
            "lease_seconds": self.lease_seconds,
        })
        task = claimed.get("task")
        if not task:
            return None

        task_id = str(task.get("task_id") or "")
        attempt_id = str(task.get("attempt_id") or "")
        objective = task.get("objective")
        if not task_id or not attempt_id or not isinstance(objective, str) or not objective.strip():
            raise RuntimeError("Claimed task is missing task_id, attempt_id, or objective.")

        message = AgentMessage.create(
            task_id=task_id,
            sender_id=str(task.get("leader_id") or "jarvis-leader"),
            recipient_id=self.agent_id,
            kind="request",
            payload={
                "attempt_id": attempt_id,
                "objective": objective,
                "task_type": task.get("task_type", "general"),
                "constraints": task.get("constraints") or [],
                "acceptance_criteria": task.get("acceptance_criteria") or [],
                "context": _context_from_task(task),
                "required_tools": task.get("required_tools") or [],
                "model": task.get("model"),
            },
        )
        renew_stop = threading.Event()
        lease_lost = threading.Event()
        renew_thread = threading.Thread(
            target=self._renew_lease_loop,
            args=(client, headers, task_id, attempt_id, renew_stop, lease_lost),
            name=f"JarvisLeaseRenewal-{self.agent_id}",
            daemon=True,
        )
        renew_thread.start()
        try:
            try:
                result = dict(self.handler(message))
            except Exception as exc:  # noqa: BLE001 - release the claim, then surface it
                renew_stop.set()
                renew_thread.join(timeout=16.0)
                self._release_after_failure(client, headers, task_id, attempt_id, exc)
                raise
            renew_stop.set()
            renew_thread.join(timeout=16.0)
            if renew_thread.is_alive():
                lease_lost.set()
                logger.error("Lease renewal thread did not stop before task completion")
            if lease_lost.is_set():
                error = RuntimeError("task lease was lost before completion")
                self._release_after_failure(client, headers, task_id, attempt_id, error)
                raise error
        finally:
            renew_stop.set()
            renew_thread.join(timeout=16.0)
        if not result.get("success"):
            self._post(client, f"/v1/agent-tasks/{task_id}/finish", headers, {
                "agent_id": self.agent_id,
                "attempt_id": attempt_id,
                "status": "failed",
                "result": result,
            })
            return {"task_id": task_id, "status": "failed", "result": result}

        finished = self._post(client, f"/v1/agent-tasks/{task_id}/finish", headers, {
            "agent_id": self.agent_id,
            "attempt_id": attempt_id,
            "status": "completed",
            "result": result,
        })
        return {"task_id": task_id, "status": "completed", "result": result, "finish": finished}

    def _lease_renewal_interval(self) -> float:
        """Renew at one-third of the lease, with a one-second minimum."""
        return max(1.0, self.lease_seconds / 3)

    def _renew_lease_loop(
        self,
        client: httpx.Client,
        headers: dict[str, str],
        task_id: str,
        attempt_id: str,
        stop_event: threading.Event,
        lease_lost: threading.Event,
    ) -> None:
        """Renew during inference; fail closed when the attempt is no longer owned."""
        interval = self._lease_renewal_interval()
        last_success = time.monotonic()
        while not stop_event.wait(interval):
            try:
                response = self._post(
                    client,
                    f"/v1/agent-tasks/{task_id}/renew",
                    headers,
                    {
                        "agent_id": self.agent_id,
                        "attempt_id": attempt_id,
                        "lease_seconds": self.lease_seconds,
                    },
                )
            except TaskQueueHTTPError as exc:
                if exc.status_code in {401, 403, 404, 409}:
                    lease_lost.set()
                    logger.error(
                        "Task lease renewal was rejected (task_id=%s, http_status=%s)",
                        task_id,
                        exc.status_code,
                    )
                    return
                if time.monotonic() - last_success >= self.lease_seconds:
                    lease_lost.set()
                    logger.error(
                        "Task lease renewal could not be confirmed before expiry "
                        "(task_id=%s, http_status=%s)",
                        task_id,
                        exc.status_code,
                    )
                    return
                logger.warning(
                    "Task lease renewal failed; retrying before expiry "
                    "(task_id=%s, http_status=%s)",
                    task_id,
                    exc.status_code,
                )
                continue
            except Exception as exc:  # noqa: BLE001 - retry transient network errors
                if time.monotonic() - last_success >= self.lease_seconds:
                    lease_lost.set()
                    logger.error(
                        "Task lease renewal could not be confirmed before expiry "
                        "(task_id=%s, error_type=%s)",
                        task_id,
                        type(exc).__name__,
                    )
                    return
                logger.warning(
                    "Task lease renewal failed; retrying before expiry "
                    "(task_id=%s, error_type=%s)",
                    task_id,
                    type(exc).__name__,
                )
                continue
            if response.get("renewed") is not True:
                lease_lost.set()
                logger.error("Task lease renewal was rejected (task_id=%s)", task_id)
                return
            last_success = time.monotonic()

    def _release_after_failure(
        self,
        client: httpx.Client,
        headers: dict[str, str],
        task_id: str,
        attempt_id: str,
        exc: Exception,
    ) -> None:
        """Return the claimed task to the queue without waiting for the lease."""
        reason = " ".join(f"{type(exc).__name__}: {exc}".split())[:500]
        try:
            self._post(
                client,
                f"/v1/agent-tasks/{task_id}/release",
                headers,
                {"agent_id": self.agent_id, "attempt_id": attempt_id, "reason": reason},
            )
        except Exception:  # noqa: BLE001 - the lease is the safety net
            logger.warning(
                "Could not release task %s through the API; its lease will recover it",
                task_id,
                exc_info=True,
            )

    def _login(self, client: httpx.Client, headers: dict[str, str]) -> None:
        """Obtain or refresh the short-lived Jarvis JWT without logging credentials."""
        if not self.username or not self.password:
            raise RuntimeError("Jarvis task API authentication failed; configure credentials to refresh the token.")
        try:
            response = client.post(
                f"{self.api_base_url}/token",
                data={"username": self.username, "password": self.password},
            )
        except httpx.HTTPError as exc:
            raise TaskQueueUnavailableError(
                "Jarvis task API login endpoint is unreachable."
            ) from exc
        if response.is_error:
            # Preserve the status so a suspended host (503) gets the
            # long unavailable backoff instead of the short error one.
            raise TaskQueueHTTPError(response.status_code, "/token")
        try:
            token = response.json().get("access_token")
        except (ValueError, AttributeError) as exc:
            raise RuntimeError("Jarvis task API login returned invalid JSON.") from exc
        if not isinstance(token, str) or not token.strip():
            raise RuntimeError("Jarvis task API login response did not contain an access token.")
        self.api_token = token
        headers["Authorization"] = f"Bearer {token}"

    def _post(
        self,
        client: httpx.Client,
        path: str,
        headers: dict[str, str],
        payload: dict[str, Any],
    ) -> dict[str, Any]:
        try:
            response = client.post(
                f"{self.api_base_url}{path}",
                headers=headers,
                json=payload,
            )
            if response.status_code == 401 and self.username and self.password:
                self._login(client, headers)
                response = client.post(
                    f"{self.api_base_url}{path}",
                    headers=headers,
                    json=payload,
                )
        except httpx.HTTPError as exc:
            raise TaskQueueUnavailableError(
                f"Jarvis task API is unreachable ({path})."
            ) from exc
        if response.is_error:
            raise TaskQueueHTTPError(response.status_code, path)
        try:
            data = response.json()
        except ValueError as exc:
            raise RuntimeError(f"Jarvis task API returned invalid JSON ({path}).") from exc
        if not isinstance(data, dict):
            raise RuntimeError(f"Jarvis task API returned an unexpected response ({path}).")
        return data
