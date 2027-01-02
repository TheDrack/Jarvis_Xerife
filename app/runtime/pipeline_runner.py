# -*- coding: utf-8 -*-
"""Pipeline Runner — Orquestra execução de pipelines YAML.
CORREÇÃO: Ajuste de caminhos, tratamento de erros em strict mode e correção de sintaxe no main.
"""

import logging
import os
import sys
from pathlib import Path
from types import SimpleNamespace
from typing import Any, Dict, Optional

import yaml

# Garante que o root do projeto esteja no sys.path ANTES de importar o Nexus:
# ao rodar direto (PIPELINE=sync_drive python app/runtime/pipeline_runner.py) o
# sys.path recebe apenas ``app/runtime`` e o import do pacote ``app`` falharia.
_PROJECT_ROOT = Path(__file__).resolve().parent.parent.parent
if str(_PROJECT_ROOT) not in sys.path:
    sys.path.insert(0, str(_PROJECT_ROOT))

# Tentativa de importação do core Nexus
try:
    from app.core.nexus import CloudMock, nexus
except ImportError:
    # Fallback para ambiente de desenvolvimento onde o path pode não estar
    # configurado
    logger = logging.getLogger("PipelineRunner")
    logger.error("Falha ao importar Nexus. Verifique o PYTHONPATH.")

    class CloudMock:
        pass

    nexus = None

# ============================================================================
# CONFIGURAÇÃO DE LOGGING
# ============================================================================

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
    datefmt="%H:%M:%S",
)
logger = logging.getLogger("PipelineRunner")

# ============================================================================
# FUNÇÕES PRINCIPAIS
# ============================================================================


def run_pipeline(
    pipeline_name: str,
    global_strict: bool = False,
    tool_approvals: Optional[Dict[str, Dict[str, Any]]] = None,
    inputs: Optional[Dict[str, Any]] = None,
) -> Dict[str, Any]:
    """
    Executa pipeline com correção de contexto para adapters.
    """
    logger.info(f"🚀 INICIANDO RUNNER: {pipeline_name}")

    # Accept both established .yml files and canonical .yaml pipeline names.
    pipeline_dir = Path("config") / "pipelines"
    candidates = (
        pipeline_dir / f"{pipeline_name}.yml",
        pipeline_dir / f"{pipeline_name}.yaml",
    )
    config_path = next((path for path in candidates if path.is_file()), candidates[0])

    if not config_path.is_file():
        logger.error(
            f"❌ Pipeline '{pipeline_name}' não encontrado em {pipeline_dir}"
        )
        return {
            "success": False,
            "error": f"Pipeline not found: {pipeline_name}",
            "status": "failed",
        }

    try:
        config = yaml.safe_load(config_path.read_text(encoding="utf-8"))
    except Exception as e:
        logger.error(f"❌ Erro ao ler pipeline: {e}")
        return {"success": False, "error": str(e), "status": "failed"}

    # Extrair configurações
    pipeline_config = config.get("components", {})
    pipeline_strict = config.get("strict", global_strict)

    # Contexto compartilhado
    context: Dict[str, Any] = {
        "pipeline": pipeline_name,
        "strict": pipeline_strict,
        "results": [],
        "artifacts": {},
    }
    runtime_inputs = dict(inputs or {})
    reserved_keys = {
        "pipeline",
        "strict",
        "results",
        "artifacts",
        "component_config",
        "assessment",
    }
    if reserved_keys.intersection(runtime_inputs):
        raise ValueError(
            f"pipeline inputs cannot override reserved keys: "
            f"{sorted(reserved_keys.intersection(runtime_inputs))}"
        )
    context.update(runtime_inputs)

    # Executar cada componente em ordem
    failed_count = 0
    for step_name, step_config in pipeline_config.items():
        success = _execute_step(
            step_name=step_name,
            step_config=step_config,
            context=context,
            is_strict=pipeline_strict,
            tool_approvals=tool_approvals,
        )

        if not success:
            failed_count += 1

        if not success and pipeline_strict:
            logger.error(
                f"💀 [STRICT] Falha crítica em '{step_name}'. Abortando."
            )
            context["status"] = "failed"
            _attach_assessment(context, pipeline_name)
            return context

    if failed_count > 0:
        logger.warning(
            f"⚠️ PIPELINE '{pipeline_name}' finalizado com {failed_count} passo(s) falho(s)."
        )

    logger.info(f"🏁 PIPELINE '{pipeline_name}' FINALIZADO.")
    context["status"] = "success" if failed_count == 0 else "partial"
    _attach_assessment(context, pipeline_name)
    return context


def _attach_assessment(context: Dict[str, Any], pipeline_name: str) -> None:
    """Assessor explícito: o runner não assina o próprio sucesso.

    O status continua sendo o que os passos reportaram (fluxo atual
    intacto), mas a conclusão ganha o veredito de assess_completion:
    sem assessor distinto e sem evidência de outro caminho, um pipeline
    "success" fica registrado como unverified, não como fato provado.
    Um componente não pode forjar o veredito: "assessment" é chave
    protegida e este carimbo roda por último, sobrescrevendo qualquer
    valor vindo de passo ou input.
    """
    from app.domain.orchestration.action_controls import (
        CompletionClaim,
        assess_completion,
    )

    refs = [
        f"step:{entry.get('step')}:{entry.get('status')}"
        for entry in context.get("results", [])
        if isinstance(entry, dict)
    ]
    assessment = assess_completion(
        _pipeline_agent_id(),
        CompletionClaim(
            summary=f"pipeline {pipeline_name}: {context.get('status')}",
            evidence_refs=refs,
        ),
    )
    context["assessment"] = assessment.to_dict()


def _pipeline_agent_id() -> str:
    """Agent identity the pipeline runner executes as.

    Same convention as the text worker (PR #911): ``JARVIS_AGENT_ID``,
    default ``mini-freellmapi-1``. The declarative config for this agent
    is the single policy source for the tool gateway (B1).
    """
    return (
        os.getenv("JARVIS_AGENT_ID", "mini-freellmapi-1").strip()
        or "mini-freellmapi-1"
    )


class _DenyAllGateway:
    """Duck-typed fail-closed gateway used only when the real gateway module
    cannot be imported. It satisfies the dispatcher's gateway protocol
    (``evaluate`` returns a verdict with ``.allowed``/``.reason``) and
    denies every call.
    """

    def evaluate(self, tool_id, *, effect=None):
        return SimpleNamespace(
            allowed=False,
            reason="no_policy",
            detail="tool gateway unavailable; fail-closed deny",
        )


def _build_tool_gateway(agent_id: str | None = None):
    """Build the fail-closed tool gateway from the declarative agent config.

    The declarative agent config (PR #911) is the single policy source:
    its ``granted_tools`` become the gateway permit list
    (``ToolGateway.from_agent_config``). When no config is found for the
    runner's agent, or the config cannot be resolved (explicit file
    missing, wrong agent declared), the gateway is built with no policy
    and denies every tool call (fail-closed, ``no_policy``). Nothing runs
    ungated: the operator grants pipeline tools by creating the agent's
    config (``JARVIS_AGENT_CONFIG_FILE``, ``JARVIS_AGENT_CONFIG_DIR``,
    ``~/.config/jarvis/agents/<agent-id>.yaml`` or
    ``<repo>/config/agents/<agent-id>.yaml``).
    """
    agent = (agent_id or _pipeline_agent_id()).strip() or "mini-freellmapi-1"
    try:
        from app.multiagent.agent_config import resolve_agent_config
        from app.multiagent.tool_gateway import ToolGateway
    except Exception as exc:  # noqa: BLE001 - fail closed when gateway cannot load
        logger.error(
            "Tool gateway unavailable (%s); denying all tool calls.", exc
        )
        return _DenyAllGateway()
    try:
        config = resolve_agent_config(agent)
    except Exception as exc:  # noqa: BLE001 - fail closed on misconfiguration
        logger.error(
            "Agent config resolution failed for %r (%s); denying all tool calls.",
            agent,
            exc,
        )
        return ToolGateway(policy=None)
    if config is None:
        logger.warning(
            "No declarative agent config for %r; tool gateway denies all "
            "calls. Create %r (or set JARVIS_AGENT_CONFIG_FILE) to grant "
            "pipeline tools.",
            agent,
            f"<config-dir>/{agent}.yaml",
        )
        return ToolGateway(policy=None)
    logger.info(
        "Tool gateway policy loaded for %r (%d granted tools).",
        agent,
        len(config.granted_tools),
    )
    return ToolGateway.from_agent_config(config)


class _UnavailableGuaranteeHooks:
    """Duck-typed fail-closed hooks used only when the real registry
    cannot be imported or built. Both evaluations raise, which the
    dispatcher converts into a structured ``hook_evaluation_failed``
    rejection: a broken hooks module blocks the tool call instead of
    letting it run unguarded or crashing the pipeline.
    """

    def evaluate_pre(self, context):
        raise RuntimeError("guarantee hooks unavailable; fail-closed")

    def evaluate_post(self, context, outcome=None):
        raise RuntimeError("guarantee hooks unavailable; fail-closed")


def _build_guarantee_hooks():
    """Build the default guarantee-hook registry, fail-closed on error."""
    try:
        from app.domain.orchestration.guarantee_hooks import (
            default_guarantee_hooks,
        )

        return default_guarantee_hooks()
    except Exception as exc:  # noqa: BLE001 - fail closed when hooks cannot load
        logger.error(
            "Guarantee hooks unavailable (%s); blocking tool calls.", exc
        )
        return _UnavailableGuaranteeHooks()


def _get_tool_dispatcher():
    """Load the manifest-backed dispatcher lazily to preserve legacy startup.

    The dispatcher is built WITH the fail-closed tool gateway (B1): the
    declarative agent config is the single policy source, and without a
    config every tool call is denied. It is also built WITH the default
    guarantee hooks (ADR-016): the permanent conventions (no secret in
    payload, risky action always confirms, ...) are enforced pre/post
    action instead of only existing as a registry nobody attaches.
    This composition root is the only production wiring point added;
    the gateway and the authorizer gates keep deciding as before.
    """
    from app.runtime.toolbox import ToolDispatcher, ToolRegistry
    from app.runtime.toolbox.audit import JsonlToolAuditSink

    return ToolDispatcher(
        ToolRegistry.from_file(),
        event_sink=JsonlToolAuditSink(),
        gateway=_build_tool_gateway(),
        guarantee_hooks=_build_guarantee_hooks(),
    )


def _execute_tool_step(
    step_name: str,
    step_config: Dict[str, Any],
    context: Dict[str, Any],
    tool_approvals: Optional[Dict[str, Dict[str, Any]]] = None,
) -> bool:
    """Execute an explicitly declared tool step through the universal dispatcher."""
    from app.runtime.toolbox import ToolRequest

    tool_id = step_config["tool_id"]
    if step_config.get("arguments_from_context") is True:
        if step_config.get("arguments"):
            context["results"].append(
                {
                    "step": step_name,
                    "status": "error",
                    "msg": "Use arguments OU arguments_from_context, não ambos.",
                }
            )
            return False
        arguments = {"context": context}
    else:
        arguments = step_config.get("arguments") or {}

    approval = (tool_approvals or {}).get(tool_id, {})
    request = ToolRequest(
        tool_id=tool_id,
        tool_version=step_config.get("tool_version"),
        capability=step_config.get("capability"),
        arguments=arguments,
        caller="pipeline_runner",
        scope=approval.get("scope", "local"),
        approval_id=approval.get("approval_id"),
        idempotency_key=approval.get("idempotency_key"),
        correlation_id=context.get("correlation_id"),
    )
    result = _get_tool_dispatcher().dispatch(request)
    context.setdefault("tool_results", {})[step_name] = result.model_dump(
        mode="json"
    )
    context["results"].append(
        {
            "step": step_name,
            "status": "success" if result.success else "error",
            "tool_id": tool_id,
            "result": result.status,
            "error_code": result.error_code,
        }
    )
    return result.success


def _execute_step(
    step_name: str,
    step_config: Dict[str, Any],
    context: Dict[str, Any],
    is_strict: bool = False,
    tool_approvals: Optional[Dict[str, Dict[str, Any]]] = None,
) -> bool:
    """
    Executa um único passo do pipeline.
    """
    if step_config.get("tool_id"):
        return _execute_tool_step(
            step_name, step_config, context, tool_approvals
        )

    component_id = step_config.get("id", step_name)
    hint_path = step_config.get("hint_path")
    step_config_data = step_config.get("config") or {}

    # O modo estrito pode vir do pipeline (``strict``) ou do próprio passo
    # (``config.strict_mode``); o passo tem precedência por ser mais específico.
    effective_strict = bool(is_strict) or bool(
        step_config_data.get("strict_mode", False)
    )

    logger.info(f"🔍 Resolvendo: {step_name} (ID: {component_id})")

    # Resolver componente via Nexus
    try:
        if not nexus:
            raise RuntimeError("Nexus engine não inicializado.")

        # hint_path é sempre encaminhado (mesmo None) para que uns registo
        # explícito de resolução fique visível em logs/testes.
        component = nexus.resolve(target_id=component_id, hint_path=hint_path)
    except Exception as e:
        logger.error(f"❌ Erro ao resolver '{component_id}': {e}")
        context["results"].append(
            {
                "step": step_name,
                "status": "error",
                "msg": f"Resolve failed: {e}",
            }
        )
        return False

    # Verificar se é CloudMock — NUNCA executar o mock: ele não implementa o
    # contrato real do componente e mascararia falhas como sucesso.
    if isinstance(component, CloudMock) or getattr(
        component, "__is_cloud_mock__", False
    ):
        msg = (
            f"❌ Componente '{component_id}' indisponível: resolvido como CloudMock "
            f"(Circuit Breaker aberto ou componente inexistente). execute() não foi chamado."
        )
        logger.error(msg)
        if effective_strict:
            raise RuntimeError(msg)
        context["results"].append(
            {"step": step_name, "status": "failed", "msg": "CloudMock active"}
        )
        return False

    # Executar componente
    logger.info(f"⚙️ Executando: {step_name}...")
    try:
        if hasattr(component, "execute") and callable(
            getattr(component, "execute", None)
        ):
            execution_context = {
                **context,
                "component_config": dict(step_config_data),
            }
            result = component.execute(execution_context)
        elif callable(component):
            result = component(
                {**context, "component_config": dict(step_config_data)}
            )
        else:
            raise TypeError(
                f"Componente '{component_id}' não possui método execute() e não é callable"
            )

        # Atualizar contexto se o retorno for dicionário
        if isinstance(result, dict):
            # Evita sobrepor chaves estruturais do runner
            for k, v in result.items():
                if k not in ["results", "pipeline", "status", "assessment"]:
                    context[k] = v

        context["results"].append(
            {"step": step_name, "status": "success", "result": "OK"}
        )
        logger.info(f"✅ {step_name} finalizado.")
        return True

    except Exception as e:
        logger.error(f"💥 ERRO EM '{step_name}': {e}", exc_info=True)
        context["results"].append(
            {"step": step_name, "status": "error", "msg": str(e)}
        )
        return False


# ============================================================================
# CLI - EXECUÇÃO DIRETA
# ============================================================================

if __name__ == "__main__":
    # O root do projeto já foi injetado no sys.path no topo do módulo.

    # Ler configurações de ambiente
    p_name = os.getenv("PIPELINE")
    g_strict = os.getenv("PIPELINE_STRICT", "false").lower() == "true"

    if p_name:
        try:
            final_context = run_pipeline(p_name, global_strict=g_strict)

            if final_context.get("status") == "success":
                logger.info("✅ Pipeline concluído com sucesso.")
                sys.exit(0)
            else:
                logger.error("❌ Pipeline falhou.")
                sys.exit(1)

        except Exception as fatal:
            logger.critical(f"💀 Falha fatal no Runner: {fatal}")
            sys.exit(1)
    else:
        print("\n[ Nexus Pipeline Runner ]")
        print(
            "Uso: PIPELINE=<nome> [PIPELINE_STRICT=true] python pipeline_runner.py"
        )
        print("Exemplo: PIPELINE=sync_drive python pipeline_runner.py\n")
        sys.exit(1)
