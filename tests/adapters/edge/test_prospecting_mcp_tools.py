from types import SimpleNamespace

import pytest
from app.adapters.edge import prospecting_mcp_tools


class FakeMCP:
    def __init__(self):
        self.tools = {}

    def tool(self, name):
        def register(function):
            self.tools[name] = function
            return function
        return register


class FakeDispatcher:
    def __init__(self, *, success=True, output=None, error_code=None):
        self.requests = []
        self.success = success
        self.output = output or {"success": True, "companies": []}
        self.error_code = error_code

    async def dispatch_async(self, request):
        self.requests.append(request)
        return SimpleNamespace(
            success=self.success,
            output=self.output,
            error_code=self.error_code,
            retryable=False,
            retry_after_seconds=None,
        )


@pytest.mark.asyncio
async def test_registers_search_and_exact_cnpj_lookup_through_tool_dispatcher():
    mcp = FakeMCP()
    dispatcher = FakeDispatcher(output={"success": True, "companies": [{"cnpj": "12345678000190"}]})

    names = prospecting_mcp_tools.register_prospecting_tools(mcp, dispatcher=dispatcher)
    search = await mcp.tools["prospecting.companies.search"](
        uf="sc",
        cnae_prefixes=["4120"],
        municipalities=["São José"],
        limit=25,
    )
    lookup = await mcp.tools["prospecting.companies.lookup"](
        cnpj="12345678000190"
    )

    assert names == ("prospecting.companies.search", "prospecting.companies.lookup")
    assert search["companies"][0]["cnpj"] == "12345678000190"
    assert lookup["success"] is True
    assert dispatcher.requests[0]["tool_id"] == "prospecting.companies.search"
    assert dispatcher.requests[0]["capability"] == prospecting_mcp_tools.PROSPECTING_SEARCH_ALIAS
    assert dispatcher.requests[0]["arguments"]["limit"] == 25
    assert dispatcher.requests[0]["arguments"]["uf"] == "SC"
    assert dispatcher.requests[0]["scope"] == "local"
    assert dispatcher.requests[1]["tool_id"] == "prospecting.companies.lookup"


@pytest.mark.asyncio
async def test_mcp_search_returns_safe_authorization_failure():
    mcp = FakeMCP()
    dispatcher = FakeDispatcher(success=False, error_code="authorization_denied")

    prospecting_mcp_tools.register_prospecting_tools(mcp, dispatcher=dispatcher)
    result = await mcp.tools["prospecting.companies.search"](
        uf="SC",
        cnae_prefixes=["41"],
    )

    assert result["success"] is False
    assert result["error_code"] == "authorization_denied"
    assert "termux_jarvis" in result["message"]


def test_dispatcher_uses_the_session_gateway_capability(monkeypatch):
    calls = []

    class Gateway:
        def require(self, capability):
            calls.append(capability)
            return {"session_id": "session-1", "capability": capability}

    class FakeRegistry:
        @classmethod
        def from_file(cls):
            return object()

    class FakePolicy:
        def __init__(self, *, principal_resolver):
            self.principal_resolver = principal_resolver

    class FakeDispatcher:
        def __init__(self, registry, *, authorizer, event_sink, **kwargs):
            self.registry = registry
            self.authorizer = authorizer
            self.event_sink = event_sink
            self.kwargs = kwargs

    monkeypatch.setattr(prospecting_mcp_tools, "ToolRegistry", FakeRegistry)
    monkeypatch.setattr(prospecting_mcp_tools, "HostToolAuthorizationPolicy", FakePolicy)
    monkeypatch.setattr(prospecting_mcp_tools, "ToolDispatcher", FakeDispatcher)
    monkeypatch.setattr(prospecting_mcp_tools, "JsonlToolAuditSink", lambda: "audit")

    dispatcher = prospecting_mcp_tools._build_dispatcher(session_gateway=Gateway())
    principal = dispatcher.authorizer.principal_resolver()

    assert calls == ["prospecting.cnpj.read"]
    assert principal.principal_id == "local-owner"
    assert principal.capabilities == frozenset({"prospecting.cnpj.read"})


@pytest.mark.asyncio
async def test_search_omits_optional_nulls_before_tool_schema_validation():
    mcp = FakeMCP()
    dispatcher = FakeDispatcher()

    prospecting_mcp_tools.register_prospecting_tools(mcp, dispatcher=dispatcher)
    await mcp.tools["prospecting.companies.search"](
        uf="SC",
        cnae_prefixes=["4120"],
    )

    arguments = dispatcher.requests[0]["arguments"]
    assert "municipalities" not in arguments
    assert "after_cnpj_basico" not in arguments
    assert arguments["limit"] == 50


def test_registers_session_authorized_outreach_controls():
    from app.application.prospecting.outreach import PlanStatus

    class Gateway:
        def __init__(self):
            self.calls = []

        def require(self, capability):
            self.calls.append(capability)
            return {"session_id": "paired-session"}

    class Service:
        def __init__(self):
            self.calls = []

        def create_plan(self, **kwargs):
            self.calls.append(("plan", kwargs))
            return SimpleNamespace(plan_id="plan-1", status=PlanStatus.PENDING_APPROVAL)

        def approve_plan(self, plan_id, *, approved_by):
            self.calls.append(("approve", plan_id, approved_by))
            return SimpleNamespace(plan_id=plan_id, status=PlanStatus.APPROVED)

        def dispatch(self, plan_id, *, idempotency_key):
            self.calls.append(("dispatch", plan_id, idempotency_key))
            return SimpleNamespace(plan_id=plan_id, status=PlanStatus.SENT)

        def block_contact(self, **kwargs):
            self.calls.append(("block", kwargs))

        def get_plan(self, plan_id):
            return SimpleNamespace(plan_id=plan_id, status=PlanStatus.SENT)

        def list_events(self, plan_id):
            return [{"event": "delivery_sent", "metadata": {"channel": "email"}}]

    mcp, gateway, service = FakeMCP(), Gateway(), Service()
    names = prospecting_mcp_tools.register_prospecting_outreach_tools(
        mcp, service=service, session_gateway=gateway
    )

    draft = mcp.tools["prospecting.outreach.plan"](
        company_id="12345678000190", channel="email", destination="sales@example.com",
        body="Apresentação", campaign_id="campaign-1",
        authorization_basis="legitimate_interest_reviewed",
        authorization_evidence_ref="review:42", subject="Contato comercial",
    )
    approved = mcp.tools["prospecting.outreach.approve"](plan_id="plan-1")
    sent = mcp.tools["prospecting.outreach.dispatch"](
        plan_id="plan-1", idempotency_key="send-1"
    )
    history = mcp.tools["prospecting.outreach.history"](plan_id="plan-1")
    blocked = mcp.tools["prospecting.outreach.block"](
        company_id="12345678000190", channel="email",
        reason="recipient_requested_stop", destination="sales@example.com",
    )

    assert names == prospecting_mcp_tools.PROSPECTING_OUTREACH_TOOLS
    assert draft["status"] == "pending_approval"
    assert approved["status"] == "approved"
    assert sent["status"] == "sent"
    assert blocked["blocked"] is True
    assert history["events"][0]["event"] == "delivery_sent"
    assert gateway.calls == ["prospecting.outreach.manage"] * 5
    assert service.calls[0][1]["authorization"].reviewed_by == "paired-session"
    assert service.calls[1] == ("approve", "plan-1", "paired-session")
    assert service.calls[2] == ("dispatch", "plan-1", "send-1")


@pytest.mark.asyncio
async def test_mcp_search_forwards_advanced_registry_filters():
    mcp = FakeMCP()
    dispatcher = FakeDispatcher()
    prospecting_mcp_tools.register_prospecting_tools(mcp, dispatcher=dispatcher)

    await mcp.tools["prospecting.companies.search"](
        uf="SC",
        cnae_prefixes=["62"],
        company_sizes=["03"],
        legal_natures=["2062"],
        neighborhoods=["Trindade"],
        postal_codes=["88036000"],
        opened_from="20200101",
        opened_to="20251231",
        capital_min=100000,
        simples_only=True,
    )

    arguments = dispatcher.requests[0]["arguments"]
    assert arguments["company_sizes"] == ["03"]
    assert arguments["legal_natures"] == ["2062"]
    assert arguments["neighborhoods"] == ["Trindade"]
    assert arguments["postal_codes"] == ["88036000"]
    assert arguments["opened_from"] == "20200101"
    assert arguments["capital_min"] == 100000
    assert arguments["simples_only"] is True


@pytest.mark.asyncio
async def test_mcp_search_forwards_presence_and_situation_filters():
    mcp = FakeMCP()
    dispatcher = FakeDispatcher()
    prospecting_mcp_tools.register_prospecting_tools(mcp, dispatcher=dispatcher)

    await mcp.tools["prospecting.companies.search"](
        uf="SC",
        cnae_prefixes=["62"],
        country_codes=["105"],
        reason_codes=["01"],
        special_situation_codes=["SITUACAO-ESPECIAL"],
        has_phone=True,
        has_email=False,
        has_fax=True,
    )

    arguments = dispatcher.requests[0]["arguments"]
    assert arguments["country_codes"] == ["105"]
    assert arguments["reason_codes"] == ["01"]
    assert arguments["special_situation_codes"] == ["SITUACAO-ESPECIAL"]
    assert arguments["has_phone"] is True
    assert arguments["has_email"] is False
    assert arguments["has_fax"] is True
