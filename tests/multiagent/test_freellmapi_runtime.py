from __future__ import annotations

import httpx
import pytest
from app.adapters.infrastructure.freellmapi_model_runtime import (
    FreeLLMAPIModelRuntimeAdapter,
)
from app.application.ports.model_runtime import (
    ModelInvocationRequest,
    ModelInvocationResult,
    ModelMessage,
    ModelRuntimeError,
    ModelUsage,
)
from app.multiagent.freellmapi_client import (
    FreeLLMAPIClient,
    FreeLLMAPIError,
    configured_provider_id,
)
from app.multiagent.freellmapi_handler import FreeLLMAgentHandler
from app.multiagent.model_runtime_factory import create_registered_model_handler
from app.multiagent.transport import AgentMessage


def client_for(handler, *, model="auto"):
    transport = httpx.MockTransport(handler)
    http_client = httpx.Client(transport=transport)
    return FreeLLMAPIClient(
        base_url="http://127.0.0.1:3001/v1/",
        api_key="test-secret",
        model=model,
        client=http_client,
    ), http_client


def test_chat_sends_openai_compatible_request_and_reports_router_metadata():
    def respond(request):
        assert request.url.path == "/v1/chat/completions"
        assert request.headers["Authorization"] == "Bearer test-secret"
        body = __import__("json").loads(request.content)
        assert body["model"] == "auto"
        assert body["stream"] is False
        assert body["messages"][0]["role"] == "system"
        return httpx.Response(
            200,
            json={
                "model": "provider/model-x",
                "choices": [{"message": {"content": "  result text  "}}],
                "usage": {"total_tokens": 17},
            },
            headers={"X-Routed-Via": "provider/model-x", "X-Fallback-Attempts": "2"},
        )

    client, owned = client_for(respond)
    try:
        result = client.chat([{"role": "system", "content": "system"}, {"role": "user", "content": "task"}])
    finally:
        owned.close()

    assert result == {
        "content": "result text",
        "model": "provider/model-x",
        "routed_via": "provider/model-x",
        "fallback_attempts": 2,
        "usage": {"total_tokens": 17},
    }


def test_chat_rejects_bad_input_and_empty_content():
    client, owned = client_for(lambda request: httpx.Response(
        200, json={"choices": [{"message": {"content": " "}}]}
    ))
    try:
        with pytest.raises(ValueError, match="messages"):
            client.chat([])
        with pytest.raises(FreeLLMAPIError, match="empty"):
            client.chat([{"role": "user", "content": "hello"}])
    finally:
        owned.close()


def test_chat_maps_http_error_without_leaking_response_body():
    client, owned = client_for(lambda request: httpx.Response(429, text="secret upstream detail"))
    try:
        with pytest.raises(FreeLLMAPIError, match="HTTP 429") as err:
            client.chat([{"role": "user", "content": "hello"}])
        assert "secret upstream detail" not in str(err.value)
        assert "test-secret" not in str(err.value)
        assert err.value.code == "rate_limited"
        assert err.value.retryable is True
    finally:
        owned.close()


def test_from_env_requires_explicit_api_key(monkeypatch):
    monkeypatch.delenv("FREELLMAPI_API_KEY", raising=False)
    monkeypatch.delenv("GEMINI_API_KEY", raising=False)
    monkeypatch.delenv("GROQ_API_KEY", raising=False)
    monkeypatch.delenv("VENICE_API_KEY", raising=False)
    with pytest.raises(FreeLLMAPIError, match="FREELLMAPI_API_KEY|GROQ_API_KEY|VENICE_API_KEY"):
        FreeLLMAPIClient.from_env()


def test_handler_scopes_request_and_returns_provider_telemetry():
    calls = []

    class FakeRuntime:
        def invoke(self, request):
            calls.append(request)
            return ModelInvocationResult(
                provider_id="venice",
                model_id="qwen/mini",
                content="Analysis complete.",
                usage=ModelUsage(total_tokens=20),
                routed_via="provider/qwen",
                fallback_attempts=1,
            )

        supports_cancellation = False

        def cancel(self, request_id):
            return False

    message = AgentMessage.create(
        task_id="task-1",
        sender_id="leader",
        recipient_id="mini-1",
        kind="request",
        payload={
            "objective": "Summarize these findings",
            "task_type": "research",
            "constraints": ["Do not invent sources"],
            "acceptance_criteria": ["State limitations"],
            "context": "Only one short finding was supplied.",
        },
    )
    result = FreeLLMAgentHandler(FakeRuntime())(message)

    request = calls[0]
    system, user = request.messages
    assert "no tool execution" in system.content
    assert "Summarize these findings" in user.content
    assert "Do not invent sources" in user.content
    assert "Only one short finding was supplied." in user.content
    assert request.model_id is None
    assert request.max_output_tokens == 1200
    assert request.temperature == 0.2
    assert result["engine"] == "freellmapi"
    assert result["provider"] == "venice"
    assert result["routed_via"] == "provider/qwen"
    assert result["fallback_attempts"] == 1
    assert result["success"] is True


def test_handler_rejects_missing_objective_without_calling_model():
    class FakeRuntime:
        supports_cancellation = False

        def invoke(self, request):
            raise AssertionError("must not call inference")

        def cancel(self, request_id):
            return False

    message = AgentMessage.create(
        task_id="task-1", sender_id="leader", recipient_id="mini-1",
        kind="request", payload={},
    )
    assert FreeLLMAgentHandler(FakeRuntime())(message) == {
        "success": False, "error": "missing_objective"
    }


def test_from_env_uses_groq_when_explicit_gateway_key_is_absent(monkeypatch):
    monkeypatch.delenv("FREELLMAPI_API_KEY", raising=False)
    monkeypatch.delenv("FREELLMAPI_BASE_URL", raising=False)
    monkeypatch.delenv("FREELLMAPI_MODEL", raising=False)
    monkeypatch.setenv("GROQ_API_KEY", "groq-test-key")
    monkeypatch.delenv("VENICE_API_KEY", raising=False)

    client = FreeLLMAPIClient.from_env()

    assert client.api_key == "groq-test-key"
    assert client.base_url == "https://api.groq.com/openai/v1"
    assert client.model == "llama-3.3-70b-versatile"


def test_from_env_uses_venice_only_when_no_groq_key_is_configured(monkeypatch):
    monkeypatch.delenv("FREELLMAPI_API_KEY", raising=False)
    monkeypatch.delenv("FREELLMAPI_BASE_URL", raising=False)
    monkeypatch.delenv("FREELLMAPI_MODEL", raising=False)
    monkeypatch.delenv("GROQ_API_KEY", raising=False)
    monkeypatch.setenv("VENICE_API_KEY", "venice-test-key")

    client = FreeLLMAPIClient.from_env()

    assert client.api_key == "venice-test-key"
    assert client.base_url == "https://api.venice.ai/api/v1"
    assert client.model == "venice-uncensored-1-2"


def test_chat_retries_a_transient_transport_error(monkeypatch):
    monkeypatch.setattr(
        "app.multiagent.freellmapi_client.TRANSPORT_RETRY_DELAY_SECONDS", 0
    )
    calls = []

    def respond(request):
        calls.append(request)
        if len(calls) == 1:
            raise httpx.RemoteProtocolError("Server disconnected")
        return httpx.Response(
            200, json={"model": "m", "choices": [{"message": {"content": "OK"}}]}
        )

    client, owned = client_for(respond)
    try:
        result = client.chat([{"role": "user", "content": "hello"}])
    finally:
        owned.close()

    assert result["content"] == "OK"
    assert len(calls) == 2, "a dropped connection must be retried once"


def test_chat_does_not_retry_a_timeout_that_would_outlive_the_lease(monkeypatch):
    monkeypatch.setattr(
        "app.multiagent.freellmapi_client.TRANSPORT_RETRY_DELAY_SECONDS", 0
    )
    calls = []

    def respond(request):
        calls.append(request)
        raise httpx.ReadTimeout("slow provider")

    client, owned = client_for(respond)
    try:
        with pytest.raises(FreeLLMAPIError, match="timed out"):
            client.chat([{"role": "user", "content": "hello"}])
    finally:
        owned.close()

    assert len(calls) == 1, "a timeout must not be retried inside the same lease"



def test_model_runtime_adapter_normalizes_usage_and_routing_metadata():
    def respond(request):
        body = __import__("json").loads(request.content)
        assert body["model"] == "model-x"
        assert body["max_tokens"] == 77
        return httpx.Response(
            200,
            json={
                "model": "provider/model-x",
                "choices": [{"message": {"content": "Normalized output"}}],
                "usage": {
                    "prompt_tokens": 11,
                    "completion_tokens": 7,
                    "total_tokens": 18,
                },
            },
            headers={"X-Routed-Via": "provider/model-x", "X-Fallback-Attempts": "1"},
        )

    client, owned = client_for(respond)
    try:
        runtime = FreeLLMAPIModelRuntimeAdapter(client, provider_id="groq")
        result = runtime.invoke(
            ModelInvocationRequest(
                messages=(ModelMessage(role="user", content="hello"),),
                model_id="model-x",
                max_output_tokens=77,
                timeout_seconds=3.0,
            )
        )
    finally:
        owned.close()

    assert result.provider_id == "groq"
    assert result.model_id == "provider/model-x"
    assert result.content == "Normalized output"
    assert result.usage == ModelUsage(
        input_tokens=11, output_tokens=7, total_tokens=18
    )
    assert result.routed_via == "provider/model-x"
    assert result.fallback_attempts == 1


def test_model_runtime_adapter_maps_rate_limit_to_retryable_sanitized_error():
    client, owned = client_for(
        lambda request: httpx.Response(429, text="secret upstream response body")
    )
    try:
        runtime = FreeLLMAPIModelRuntimeAdapter(client, provider_id="venice")
        with pytest.raises(ModelRuntimeError) as captured:
            runtime.invoke(
                ModelInvocationRequest(
                    messages=(ModelMessage(role="user", content="hello"),)
                )
            )
    finally:
        owned.close()

    error = captured.value
    assert error.code == "rate_limited"
    assert error.provider_id == "venice"
    assert error.retryable is True
    assert "secret upstream response body" not in str(error)


def test_model_runtime_adapter_explicitly_reports_cancellation_unsupported():
    client, owned = client_for(lambda request: httpx.Response(
        200, json={"choices": [{"message": {"content": "ok"}}]}
    ))
    try:
        runtime = FreeLLMAPIModelRuntimeAdapter(client)
        assert runtime.supports_cancellation is False
        assert runtime.cancel("request-1") is False
    finally:
        owned.close()


def test_model_invocation_request_rejects_invalid_limits_and_messages():
    with pytest.raises(ValueError, match="temperature"):
        ModelInvocationRequest(
            messages=(ModelMessage(role="user", content="hello"),),
            temperature=float("nan"),
        )
    with pytest.raises(ValueError, match="max_output_tokens"):
        ModelInvocationRequest(
            messages=(ModelMessage(role="user", content="hello"),),
            max_output_tokens=0,
        )
    with pytest.raises(ValueError, match="messages"):
        ModelInvocationRequest(messages=())
    with pytest.raises(ValueError, match="role"):
        ModelMessage(role="tool", content="tool output")



def test_registered_model_handler_composes_registry_and_provider_runtime():
    client, owned = client_for(
        lambda request: httpx.Response(
            200,
            json={"model": "provider/model-a", "choices": [{"message": {"content": "OK"}}]},
        ),
        model="configured/model",
    )
    try:
        handler = create_registered_model_handler(client, provider_id="test-provider")
        message = AgentMessage.create(
            task_id="registry-task", sender_id="leader", recipient_id="mini",
            kind="request", payload={"objective": "run"},
        )
        result = handler(message)
        assert result["success"] is True
        assert result["provider"] == "test-provider"
        assert result["model"] == "provider/model-a"
    finally:
        owned.close()


def test_configured_provider_id_prefers_explicit_identity(monkeypatch):
    monkeypatch.setenv("JARVIS_AGENT_MODEL_PROVIDER", "venice")
    monkeypatch.setenv("FREELLMAPI_PROVIDER", "groq")
    monkeypatch.setenv("FREELLMAPI_API_KEY", "gateway-key")
    assert configured_provider_id() == "venice"


def test_configured_provider_id_detects_fallback_provider(monkeypatch):
    monkeypatch.delenv("JARVIS_AGENT_MODEL_PROVIDER", raising=False)
    monkeypatch.delenv("FREELLMAPI_PROVIDER", raising=False)
    monkeypatch.delenv("FREELLMAPI_API_KEY", raising=False)
    monkeypatch.setenv("GROQ_API_KEY", "groq-key")
    monkeypatch.setenv("VENICE_API_KEY", "venice-key")
    assert configured_provider_id() == "groq"


def test_registered_android_app_handler_uses_provider_neutral_local_runtime():
    from app.adapters.infrastructure.android_app_model_runtime import (
        AndroidAppLLMRuntimeAdapter,
    )
    from app.multiagent.model_runtime_factory import (
        create_registered_android_app_handler,
    )

    handler = create_registered_android_app_handler(provider_id="android_app:claude")

    assert isinstance(handler.runtime, AndroidAppLLMRuntimeAdapter)
    assert handler.runtime.provider_id == "android_app:claude"
    assert handler.engine == "android_app:claude"


def _clear_provider_env(monkeypatch):
    for name in (
        "JARVIS_AGENT_MODEL_PROVIDER",
        "FREELLMAPI_PROVIDER",
        "FREELLMAPI_API_KEY",
        "FREELLMAPI_BASE_URL",
        "FREELLMAPI_MODEL",
        "GEMINI_API_KEY",
        "GROQ_API_KEY",
        "VENICE_API_KEY",
    ):
        monkeypatch.delenv(name, raising=False)


def test_configured_provider_id_detects_gemini_key(monkeypatch):
    _clear_provider_env(monkeypatch)
    monkeypatch.setenv("GEMINI_API_KEY", "gemini-key")
    assert configured_provider_id() == "gemini"


def test_configured_provider_id_prefers_groq_over_gemini_key(monkeypatch):
    _clear_provider_env(monkeypatch)
    monkeypatch.setenv("GROQ_API_KEY", "groq-key")
    monkeypatch.setenv("GEMINI_API_KEY", "gemini-key")
    assert configured_provider_id() == "groq"


def test_from_env_uses_gemini_key_when_gateway_key_absent(monkeypatch):
    _clear_provider_env(monkeypatch)
    monkeypatch.setenv("FREELLMAPI_PROVIDER", "gemini")
    monkeypatch.setenv(
        "FREELLMAPI_BASE_URL", "https://generativelanguage.googleapis.com/v1beta/openai/"
    )
    monkeypatch.setenv("FREELLMAPI_MODEL", "gemini-2.5-flash")
    monkeypatch.setenv("GEMINI_API_KEY", "gemini-test-key")

    client = FreeLLMAPIClient.from_env()

    assert client.api_key == "gemini-test-key"
    assert client.base_url == "https://generativelanguage.googleapis.com/v1beta/openai"
    assert client.model == "gemini-2.5-flash"


def test_from_env_uses_per_agent_gemini_key(monkeypatch):
    _clear_provider_env(monkeypatch)
    monkeypatch.setenv("JARVIS_AGENT_MODEL_PROVIDER_MINI_1", "gemini")
    monkeypatch.setenv(
        "FREELLMAPI_BASE_URL", "https://generativelanguage.googleapis.com/v1beta/openai/"
    )
    monkeypatch.setenv("FREELLMAPI_MODEL", "gemini-2.5-flash")
    monkeypatch.setenv("GEMINI_API_KEY_MINI_1", "agent-gemini-key")

    client = FreeLLMAPIClient.from_env(agent_id="mini-1")

    assert client.api_key == "agent-gemini-key"
    assert client.model == "gemini-2.5-flash"


def test_from_env_prefers_gateway_key_over_gemini_key(monkeypatch):
    _clear_provider_env(monkeypatch)
    monkeypatch.setenv("FREELLMAPI_PROVIDER", "gemini")
    monkeypatch.setenv(
        "FREELLMAPI_BASE_URL", "https://generativelanguage.googleapis.com/v1beta/openai/"
    )
    monkeypatch.setenv("FREELLMAPI_MODEL", "gemini-2.5-flash")
    monkeypatch.setenv("FREELLMAPI_API_KEY", "gateway-key")
    monkeypatch.setenv("GEMINI_API_KEY", "gemini-key")

    client = FreeLLMAPIClient.from_env()

    assert client.api_key == "gateway-key"


def test_from_env_gemini_still_requires_base_url_and_explicit_model(monkeypatch):
    _clear_provider_env(monkeypatch)
    monkeypatch.setenv("FREELLMAPI_PROVIDER", "gemini")
    monkeypatch.setenv("GEMINI_API_KEY", "gemini-key")

    with pytest.raises(FreeLLMAPIError, match="requires FREELLMAPI_API_KEY"):
        FreeLLMAPIClient.from_env()

    monkeypatch.setenv(
        "FREELLMAPI_BASE_URL", "https://generativelanguage.googleapis.com/v1beta/openai/"
    )
    monkeypatch.setenv("FREELLMAPI_MODEL", "auto")
    with pytest.raises(FreeLLMAPIError, match="requires FREELLMAPI_API_KEY"):
        FreeLLMAPIClient.from_env()
