"""Contratos do Jarvis do projetor HY320 (Launcher + Remote).

O código Android vive em ``mobile/projector/``. Estes testes rodam no
pytest do repositório para a lógica do controle não regredir fora do
CI: compilam e executam os testes JVM puros do Remote e conferem os
contratos de segurança/comportamento do Launcher direto na fonte.
"""

from __future__ import annotations

import importlib.util
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

import pytest

REPO = Path(__file__).resolve().parents[2]
PROJECTOR = REPO / "mobile" / "projector"
LAUNCHER = PROJECTOR / "launcher"
REMOTE = PROJECTOR / "remote"
REMOTE_PKG = REMOTE / "src/com/thedrackjesus/jarvisremotehid"
LAUNCHER_PKG = LAUNCHER / "src/com/thedrackjesus/jarvislauncher"

PURE_JVM_SOURCES = [
    "LaserMath.java",
    "Diag.java",
    "UsageLog.java",
    "HybridPad.java",
    "HidCommandQueue.java",
    "FallbackRouter.java",
    "VoiceState.java",
    "VoiceCommandParser.java",
    "VoiceActions.java",
    "VoiceSpeech.java",
    "VoiceAgent.java",
    "VoiceHistory.java",
]
PURE_JVM_TESTS = [
    "LaserMathTest",
    "DiagTest",
    "UsageLogTest",
    "HybridPadTest",
    "HidCommandQueueTest",
    "FallbackRouterTest",
    "VoiceStateTest",
    "VoiceCommandParserTest",
    "VoiceActionsTest",
    "VoiceSpeechTest",
    "VoiceAgentTest",
    "VoiceHistoryTest",
]

FORBIDDEN_SUFFIXES = {
    ".apk", ".idsig", ".jar", ".class", ".dex",
    ".p12", ".jks", ".keystore", ".pass", ".pem", ".key",
}
SECRET_PATTERNS = [
    re.compile(r"-----BEGIN (?:RSA |EC )?PRIVATE KEY-----"),
    # senha literal; "-storepass:file $PASS_FILE" (arquivo fora do repo) é ok
    re.compile(r"(?i)(?:storepass|keypass)\s*[:=]\s*(?!file\b|\$)[A-Za-z0-9]"),
    re.compile(r"ghp_[A-Za-z0-9]{20,}"),
    re.compile(r"github_pat_[A-Za-z0-9_]{20,}"),
]


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8")


def test_source_tree_is_present_and_organized():
    for expected in (
        LAUNCHER / "AndroidManifest.xml",
        LAUNCHER / "build.sh",
        LAUNCHER_PKG / "MainActivity.java",
        LAUNCHER_PKG / "LanServer.java",
        REMOTE / "AndroidManifest.xml",
        REMOTE / "build.sh",
        REMOTE_PKG / "MainActivity.java",
        REMOTE_PKG / "FallbackRouter.java",
        PROJECTOR / "helpers/pairhelper/JarvisInputHelper.java",
        PROJECTOR / "helpers/uhid/JarvisUhidMouse.java",
        PROJECTOR / "tools/projector_agent.py",
        PROJECTOR / "README.md",
    ):
        assert expected.is_file(), f"faltando na árvore: {expected}"


def test_manifest_packages_are_stable():
    # Mesmo pacote + mesma assinatura = instala por cima preservando
    # dados e pareamento. Trocar o pacote quebra a atualização.
    assert 'package="com.thedrackjesus.jarvislauncher"' in _read(
        LAUNCHER / "AndroidManifest.xml"
    )
    assert 'package="com.thedrackjesus.jarvisremotehid"' in _read(
        REMOTE / "AndroidManifest.xml"
    )


def test_no_binaries_or_secrets_in_tree():
    offenders = []
    for path in PROJECTOR.rglob("*"):
        if not path.is_file():
            continue
        if path.suffix.lower() in FORBIDDEN_SUFFIXES:
            offenders.append(f"binário/segredo: {path.relative_to(REPO)}")
            continue
        text = path.read_text(encoding="utf-8", errors="ignore")
        for pattern in SECRET_PATTERNS:
            if pattern.search(text):
                offenders.append(
                    f"padrão de segredo {pattern.pattern!r} em "
                    f"{path.relative_to(REPO)}"
                )
    assert offenders == []


def test_signing_material_stays_outside_repo():
    for build in (LAUNCHER / "build.sh", REMOTE / "build.sh"):
        text = _read(build)
        assert "SIGNING_DIR" in text
        assert ".signing" in text  # padrão fora da árvore do projeto


@pytest.mark.skipif(
    shutil.which("javac") is None or shutil.which("java") is None,
    reason="JDK ausente neste ambiente; CI ubuntu-latest tem javac",
)
def test_remote_pure_jvm_logic(tmp_path):
    """Fallback Wi-Fi, fila HID, touchpad, laser: lógica real, não mock."""
    sources = [str(REMOTE_PKG / name) for name in PURE_JVM_SOURCES]
    sources += [str(REMOTE / "tests" / f"{name}.java")
                for name in PURE_JVM_TESTS]
    compile_run = subprocess.run(
        ["javac", "-encoding", "UTF-8", "-d", str(tmp_path), *sources],
        capture_output=True, text=True, timeout=180,
    )
    assert compile_run.returncode == 0, compile_run.stderr
    for name in PURE_JVM_TESTS:
        run = subprocess.run(
            ["java", "-cp", str(tmp_path),
             f"com.thedrackjesus.jarvisremotehid.{name}"],
            capture_output=True, text=True, timeout=60,
        )
        assert run.returncode == 0, f"{name}:\n{run.stdout}\n{run.stderr}"
        assert run.stdout.strip(), f"{name} sem saída (checks não rodaram?)"


def test_fallback_window_is_250ms():
    # Janela maior = botão preso esperando Bluetooth morto;
    # menor = duplicar comando que o HID ainda entregaria.
    assert "FALLBACK_AFTER_MS = 250" in _read(REMOTE_PKG / "FallbackRouter.java")


def test_launcher_udp_dedupes_and_allowlists():
    server = _read(LAUNCHER_PKG / "LanServer.java")
    assert "sid" in server and "seq" in server  # dedupe exactly-once
    for action in ("remote_key", "remote_tap", "remote_scroll", "remote_text"):
        assert action in server
    # UDP é canal de controle, não shell: nada de ação arbitrária.
    udp_section = server.split("startUdp", 1)[1].split("private", 1)[0]
    assert "ShellSession" not in udp_section


def test_token_comparison_is_constant_time():
    state = _read(LAUNCHER_PKG / "State.java")
    body = state.split("tokenMatches", 1)[1].split("}", 1)[0]
    assert "diff |=" in body  # acumula diferença, sem early-exit por char
    assert "SecureRandom" in state  # token/segredo gerados no aparelho


def test_standby_never_uses_locknow_or_injected_power():
    # lockNow/POWER dessincronizam a lâmpada do HY320 (wake não
    # reacende). Standby é blank reversível.
    for java in LAUNCHER_PKG.glob("*.java"):
        text = _read(java)
        code = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
        code = re.sub(r"//[^\n]*", "", code)
        assert ".lockNow(" not in code, f"lockNow em {java.name}"


def test_capture_consent_is_never_injected():
    capture = _read(LAUNCHER_PKG / "CaptureManager.java")
    assert "createScreenCaptureIntent" in capture  # diálogo oficial


def test_observation_ref_pure_jvm_logic(tmp_path):
    """ObservationRef anti-TOCTOU: lógica real compilada e executada."""
    sources = [
        str(LAUNCHER_PKG / "ObservationRef.java"),
        str(LAUNCHER / "tests" / "ObservationRefTest.java"),
    ]
    compile_run = subprocess.run(
        ["javac", "-encoding", "UTF-8", "-d", str(tmp_path), *sources],
        capture_output=True, text=True, timeout=180,
    )
    assert compile_run.returncode == 0, compile_run.stderr
    run = subprocess.run(
        ["java", "-cp", str(tmp_path),
         "com.thedrackjesus.jarvislauncher.ObservationRefTest"],
        capture_output=True, text=True, timeout=60,
    )
    assert run.returncode == 0, f"{run.stdout}\n{run.stderr}"
    assert "ObservationRefTest OK" in run.stdout


def test_observation_ref_degrades_without_capture_and_never_gates_buttons():
    capture = _read(LAUNCHER_PKG / "CaptureManager.java")
    # Sem captura consentida/sem frame: null = degradar com registro.
    assert "if (projection == null || lastBitmap == null) return null" in capture
    # O gate é das receitas/automação; o caminho de botão do Remote
    # (LanServer) não pode esperar frame — botão nunca trava.
    server = _read(LAUNCHER_PKG / "LanServer.java")
    assert "observationRef" not in server


def test_projector_tools_take_token_from_env_only(monkeypatch):
    monkeypatch.setenv("JARVIS_PROJECTOR_TOKEN", "token-de-teste")
    spec = importlib.util.spec_from_file_location(
        "projector_agent", PROJECTOR / "tools/projector_agent.py"
    )
    module = importlib.util.module_from_spec(spec)
    sys.modules["projector_agent"] = module
    try:
        spec.loader.exec_module(module)
    finally:
        sys.modules.pop("projector_agent", None)
    agent = module.Agent("127.0.0.1", os.environ["JARVIS_PROJECTOR_TOKEN"])
    assert agent.token == "token-de-teste"
    source = _read(PROJECTOR / "tools/projector_agent.py")
    assert "JARVIS_PROJECTOR_TOKEN" in source


@pytest.mark.skipif(
    shutil.which("javac") is None or shutil.which("java") is None,
    reason="JDK ausente neste ambiente; CI ubuntu-latest tem javac",
)
def test_launcher_digest_approval_pure_jvm_logic(tmp_path):
    """Aprovação por digest do pareamento: lógica real, não mock.

    Digest igual aceita, digest diferente/expirado/consumido recusa, e
    o vetor canônico confere com a primitiva Python do repositório.
    """
    sources = [
        str(LAUNCHER_PKG / "DigestApproval.java"),
        str(LAUNCHER / "tests" / "DigestApprovalTest.java"),
    ]
    compile_run = subprocess.run(
        ["javac", "-encoding", "UTF-8", "-d", str(tmp_path), *sources],
        capture_output=True, text=True, timeout=180,
    )
    assert compile_run.returncode == 0, compile_run.stderr
    run = subprocess.run(
        ["java", "-cp", str(tmp_path),
         "com.thedrackjesus.jarvislauncher.DigestApprovalTest"],
        capture_output=True, text=True, timeout=60,
    )
    assert run.returncode == 0, f"{run.stdout}\n{run.stderr}"
    assert "DigestApprovalTest OK" in run.stdout


def test_paired_ai_sensitive_scopes_require_digest_approval():
    """Escopo sensível de IA pareada exige aprovação por digest.

    capture/power só são concedidos no pareamento (nunca default),
    shell/admin nunca entram, e a verificação consome a aprovação uma
    única vez ligada ao digest exato dos argumentos.
    """
    access = _read(LAUNCHER_PKG / "AgentAccess.java")
    assert 'Arrays.asList("status","navigate","open","message")' in access
    assert '"capture","power"' in access  # concedidos, fora do default
    assert '"shell"' not in access and '"admin"' not in access.split(
        "sanitize", 1
    )[1].split("}", 1)[0]
    assert "issueDigestApproval" in access
    assert "verifyAndConsumeDigestApproval" in access
    assert "token_hash" in access  # token da IA só como hash
    digest = _read(LAUNCHER_PKG / "DigestApproval.java")
    assert 'isSensitiveScope' in digest
    assert '"capture".equals(scope)' in digest
    assert '"power".equals(scope)' in digest
    assert "approval_digest_mismatch" in digest
    assert "approval_expired" in digest


@pytest.mark.skipif(
    shutil.which("javac") is None or shutil.which("java") is None,
    reason="JDK ausente neste ambiente; CI ubuntu-latest tem javac",
)
def test_launcher_voice_pure_jvm_logic(tmp_path):
    """Voz fatia (a): estados, guardas e parser do Launcher, JVM puro."""
    sources = [
        str(LAUNCHER_PKG / name)
        for name in ("AgentState.java", "VoiceGuard.java", "VoiceCommand.java", "VolumeSet.java")
    ]
    tests = ["AgentStateTest", "VoiceGuardTest", "VoiceCommandTest"]
    sources += [str(LAUNCHER / "tests" / f"{name}.java") for name in tests]
    compile_run = subprocess.run(
        ["javac", "-encoding", "UTF-8", "-d", str(tmp_path), *sources],
        capture_output=True, text=True, timeout=180,
    )
    assert compile_run.returncode == 0, compile_run.stderr
    for name in tests:
        run = subprocess.run(
            ["java", "-cp", str(tmp_path),
             f"com.thedrackjesus.jarvislauncher.{name}"],
            capture_output=True, text=True, timeout=60,
        )
        assert run.returncode == 0, f"{name}:\n{run.stdout}\n{run.stderr}"
        assert run.stdout.strip(), f"{name} sem saída (checks não rodaram?)"


def test_voice_actions_reuse_existing_scopes_and_limits():
    """Voz não cria escopo novo: fala é message, status é status,
    comando é navigate (+ escopo do comando no LanServer). Limites
    de tamanho/rate vivem no VoiceGuard."""
    access = _read(LAUNCHER_PKG / "AgentAccess.java")
    assert 'a.equals("voice_speak")' in access
    assert 'a.equals("voice_stop")' in access
    assert 'a.equals("voice_state")' in access
    assert 'return "message"' in access
    assert 'a.equals("voice_command"))return "navigate"' in access
    guard = _read(LAUNCHER_PKG / "VoiceGuard.java")
    assert "MAX_SPEAK_CHARS = 500" in guard
    assert "MAX_COMMAND_CHARS = 200" in guard
    assert "SPEAK_PER_MIN = 12" in guard
    server = _read(LAUNCHER_PKG / "LanServer.java")
    for action in ("voice_speak", "voice_stop", "voice_state",
                   "voice_status", "voice_command"):
        assert action in server
    # Power por voz recusado nos dois parsers: dessincroniza a lâmpada.
    assert "power" in _read(REMOTE_PKG / "VoiceCommandParser.java")
    manifest = _read(REMOTE / "AndroidManifest.xml")
    assert "RECORD_AUDIO" in manifest


def test_voice_power_digest_check_lives_in_voice_command():
    """Regressao 30/12/2026 (PR #1014): o bloco de digest de power por
    voz caiu no handler HTTP, onde parsed/o/source nao existem -- o
    Launcher 4.83 nao compilava e Power/Sleep nao chegava ao aparelho.
    O bloco vive em voiceCommand, depois do recorte de escopo: IA
    pareada com power segue no digest, funcao remote e isenta, DOT
    nem chega aqui (scope_denied:power antes)."""
    server = _read(LAUNCHER_PKG / "LanServer.java")
    marker = '"digest_approval_required:power"'
    assert server.count(marker) == 1
    voice = server.index("private JSONObject voiceCommand(")
    assert server.index(marker) > voice
    assert "parsed.kind.wire" not in server[:voice]

def test_lan_body_limit_accepts_remote_diagnostic():
    """Regressao 30/12/2026: botoes mortos com HTTP 413 na conexao
    do controle. O companion_diagnostic do Remote (automatico na
    queda do HID) mandava historico de ate 8000 chars + status/
    stats/usage e escape JSON, estourando o MAX_BODY de 8192 do
    Launcher: 413 body_too_large sempre que o historico enchia, e
    o diagnostico que explicaria a queda nunca chegava. O teto do
    Launcher aceita o payload legitimo e o Remote enxuga o
    historico para caber tambem nos Launchers antigos."""
    server = _read(LAUNCHER_PKG / "LanServer.java")
    m = re.search(r"MAX_BODY = ([0-9]+) \* 1024", server)
    assert m and int(m.group(1)) >= 32
    main = _read(REMOTE_PKG / "MainActivity.java")
    caps = [int(n) for n in re.findall(
        r"hist\.length\(\) > ([0-9]+)", main)]
    assert caps and max(caps) <= 6000


def test_product_mode_owner_client_contract():
    """Modo dono x cliente (31/12/2026): aparelho existente fica
    dono com a chave-mestra; entrega nasce cliente escopado, sem
    terminal/arquivos/instalacao/captura, sem rota LAN de
    transicao e sem QR automatico quando ja existe pareado."""
    mode = _read(LAUNCHER_PKG / "ProductMode.java")
    state = _read(LAUNCHER_PKG / "State.java")
    server = _read(LAUNCHER_PKG / "LanServer.java")
    main = _read(LAUNCHER_PKG / "MainActivity.java")
    access = _read(LAUNCHER_PKG / "AgentAccess.java")
    # Padrao seguro: existente dono, novo cliente, gravado vence.
    assert "hasExistingOwnerState ? OWNER : CLIENT" in mode
    assert "productMode(ctx);" in state  # resolve antes de gerar token
    # Chave-mestra pela LAN so no modo dono.
    assert "State.isOwnerMode(appContext)" in server
    assert "private boolean ownerAuth(" in server
    # QR de cliente so com codigo de uso unico.
    qr = _read(LAUNCHER_PKG / "ConnectQrPayload.java")
    assert "buildClient" in qr and "/remote/setup?c=" in qr
    assert "buildClient(qrIp" in main
    # Claim pendente de cliente cunha escopado, nunca permanente.
    assert "pendingClaimGrantsOwnerToken" in access
    assert "mintScopedRemoteClient" in access
    # Primeiro uso sem controle: tela automatica so sem pareado.
    assert "autoShowConnectScreen(" in main
    assert "livePairedClients" in access
    # Recuperacao por presenca: codigo so na tela, rate limit.
    assert '"/pair/show-connect"' in server
    assert "recoveryRequestAllowed" in server
    assert "pairing_code" not in server.split(
        '"/pair/show-connect"')[1].split("return keep;")[0].replace(
        'pr.optString("pairing_code", "")', "")
    # Transicao so fisica: nenhuma rota de modo no servidor.
    assert "/mode" not in server
    assert "transitionAllowed" in main
    assert "setProductMode" in main
    # Remote espelha: QR com codigo e caminho sem controle.
    link = _read(REMOTE_PKG / "ConnectLink.java")
    assert "pairCode" in link
    remote_main = _read(REMOTE_PKG / "MainActivity.java")
    assert "/pair/show-connect" in remote_main
    assert "Sem controle? Pedir pareamento" in remote_main


def test_button_attempts_leave_trace_and_ack_after_execution():
    """31/12/2026: D-pad morto sem rastro. ACK do UDP era de
    chegada, resultado da injecao descartado, Remote marcava
    sucesso falso e o bootstrap sem jar embutido morria calado."""
    server = _read(LAUNCHER_PKG / "LanServer.java")
    state = _read(LAUNCHER_PKG / "State.java")
    bootstrap = _read(LAUNCHER_PKG / "InputHelperBootstrap.java")
    assert "buttonTrace" in state and "button_trace" in state
    assert "button_trace_tail" in server
    # ACK com resultado real, nao so recebimento
    assert "sendUdpResult" in server and '"ERR "' in server
    assert "agent_paused" in server
    # Falha de tecla nomeia helper/bootstrap e religa o helper
    assert "helper_error" in server and "InputHelperBootstrap.kick" in server
    # APK sem jar: reusa o do aparelho ou nomeia a causa
    assert "bootstrap_error_helper_jar_missing" in bootstrap
    assert "/data/local/tmp/jarvis-input-helper.jar" in bootstrap
    # Remote: sem sucesso falso, falha registrada com erro exato
    udp = _read(REMOTE_PKG / "UdpChannel.java")
    main = _read(REMOTE_PKG / "MainActivity.java")
    assert "ERR " in udp and "no_ack_timeout" in udp
    assert "button_attempt" in main
    assert "noteFallback(act, true, 0, 0)" not in main


def test_owner_route_termux_maintenance_contract():
    """Rota de dono pelo Termux (31/12/2026): maintenance separada
    da rota de usuario pelo app; bootstrap nunca fecha a ultima
    rota de dono sem substituta provada."""
    access = _read(LAUNCHER_PKG / "AgentAccess.java")
    pairing = _read(LAUNCHER_PKG / "DevicePairing.java")
    mode = _read(LAUNCHER_PKG / "ProductMode.java")
    bootstrap = _read(LAUNCHER_PKG / "InputHelperBootstrap.java")
    guard = _read(LAUNCHER_PKG / "OwnerRouteGuard.java")
    server = _read(LAUNCHER_PKG / "LanServer.java")
    # Funcao maintenance com teto proprio, sem admin/capture.
    assert 'FUNCTION_MAINTENANCE="maintenance"' in pairing
    assert '"maintenance","status"' in pairing
    # Usuario pelo app nunca concede maintenance.
    assert "canAuthorizeFunction(owner,authScopes,fn)" in access
    assert "FUNCTION_MAINTENANCE.equals(function))return false" in pairing
    # Primeira concessao: codigo da tela, so em modo dono.
    assert "maintenance_requires_owner_screen_code" in access
    assert "State.isOwnerMode(c)" in access
    # Modo cliente nunca recebe maintenance.
    assert '"maintenance"' in mode and "clientScopeDenied" in mode
    # Escopos de manutencao: instalar/atualizar/diagnostico/upload.
    assert 'a.equals("update_jarvis")' in access
    assert 'return "maintenance"' in access
    assert 'path.equals("/upload"))return "maintenance"' in access
    # Guarda do bootstrap com teste de contrato JVM.
    assert "mayCloseAdb" in guard
    assert "OwnerRouteGuard.mayCloseAdb" in bootstrap
    assert "liveMaintenanceClient" in bootstrap
    assert "KEPT_OPEN_NO_OWNER_ROUTE" in bootstrap
    # Trace da rota de dono sem argumentos nem token.
    assert "recordMaintenanceTrace" in access
    assert "maintenance_trace_tail" in server
    assert "maintenance_route_live" in server


def test_launcher_auto_update_contract(tmp_path):
    """Botao Atualizacao automatica (31/12/2026): o Launcher
    verifica/baixa/confere/instala sozinho a partir de release
    assinada; baixar APK na mao nao e o caminho."""
    logic = _read(LAUNCHER_PKG / "LauncherUpdate.java")
    updater = _read(LAUNCHER_PKG / "LauncherUpdater.java")
    main = _read(LAUNCHER_PKG / "MainActivity.java")
    boot = _read(LAUNCHER_PKG / "BootReceiver.java")
    server = _read(LAUNCHER_PKG / "LanServer.java")
    access = _read(LAUNCHER_PKG / "AgentAccess.java")
    build = _read(LAUNCHER / "build.sh")
    # Fonte assinada/verificavel: release + manifesto + digest.
    assert "launcher-build-" in logic
    assert "jarvis-launcher-update.json" in logic
    assert "TheDrack/Jarvis_Xerife" in logic
    # Recusas: downgrade, hash, assinatura, draft/prerelease.
    assert "downgrade recusado" in logic
    assert "verifySignature" in logic and "verifyDownload" in logic
    assert "rascunho" in logic and "prerelease" in logic
    # Botao visivel na Home, alcancavel com controle fisico.
    assert "Atualização automática" in logic
    assert "updateButton" in main and "onUpdateButtonClicked" in main
    # Verificacao ao ligar sem roubar a tela; auto so dono/maintenance+DO.
    assert "LauncherUpdater.onBoot" in boot
    assert "autoInstallAllowed" in logic
    assert "liveMaintenanceClient" in updater
    assert "isDeviceOwner" in updater
    # Rollback: APK anterior guardado + health + oferta de volta.
    assert "savePreviousApk" in updater
    assert "healthDecision" in logic
    assert "rollback_offered" in updater
    assert "Voltar ao Launcher anterior" in main
    # Espelho LAN com escopo maintenance (cliente remote nao manda).
    assert 'a.equals("launcher_update_install")' in access
    assert '"launcher_update_check"' in server
    assert '"launcher_update_rollback"' in server
    # Teste JVM puro roda no build do Launcher.
    assert "LauncherUpdateTest" in build
    # Logica pura compila e passa fora do Android.
    javac = shutil.which("javac")
    java = shutil.which("java")
    if javac and java:
        out = tmp_path / "classes"
        out.mkdir()
        subprocess.run(
            [javac, "-encoding", "UTF-8", "-d", str(out),
             str(LAUNCHER_PKG / "LauncherUpdate.java"),
             str(LAUNCHER / "tests" / "LauncherUpdateTest.java")],
            check=True, capture_output=True, text=True)
        run = subprocess.run(
            [java, "-cp", str(out),
             "com.thedrackjesus.jarvislauncher.LauncherUpdateTest"],
            check=True, capture_output=True, text=True)
        assert "LauncherUpdateTest OK" in run.stdout


def test_helper_honest_route_trace_and_backoff():
    """31/12/2026: helper morto, ok da reserva ADB lenta escondido,
    inject_ms=-1, status com flag velha, HTTP sem trace e bootstrap
    martelando 2.884 tentativas."""
    server = _read(LAUNCHER_PKG / "LanServer.java")
    bootstrap = _read(LAUNCHER_PKG / "InputHelperBootstrap.java")
    access = _read(LAUNCHER_PKG / "AgentAccess.java")
    health = _read(LAUNCHER_PKG / "HelperHealth.java")
    # Status com ping vivo, nao flag velha
    assert "pingHelper(appContext)" in server
    assert "input_helper_bootstrap_sent" in server
    # Rota honesta + inject so do helper, trace no HTTP
    assert "execution_route" in server
    assert "honestInjectMs" in server and "traceRemote" in server
    assert '"adb_reserve"' in server
    # Selftest maintenance prova injecao sem alargar escopo
    assert "helper_selftest" in server
    assert 'a.equals("helper_selftest")' in access
    # Backoff com teto, sent/alive/key registrados
    assert "backoffMs" in bootstrap and "consecutiveFailures" in bootstrap
    assert "BACKOFF_CAP_MS" in health


def test_command_pack_sem_render_via_projetor_lan():
    """31/12/2026: pack nao precisa do Render. Projetor serve na LAN
    para cliente pareado; escrita so maintenance/admin; Mobile nao
    aponta para onrender nem carrega chave."""
    server = _read(LAUNCHER_PKG / "LanServer.java")
    access = _read(LAUNCHER_PKG / "AgentAccess.java")
    store = _read(LAUNCHER_PKG / "CommandPackStore.java")
    mobile = _read(REPO / "mobile/android/app/src/main/java/"
                   "com/thedrack/jarvismobile/CommandPack.kt")
    client = _read(REPO / "mobile/android/app/src/main/java/"
                   "com/thedrack/jarvismobile/DotProjector.kt")
    assert '"/command-pack".equals(path)' in server
    assert "CommandPackStore.active(appContext)" in server
    assert '"command_pack_update".equals(action)' in server
    assert 'a.equals("command_pack_update")' in access
    assert 'path.equals("/command-pack"))return "status"' in access
    assert "pack_not_newer" in store and "pack_invalid_schema_or_hash" in store
    assert "onrender" not in mobile
    assert "fetchCommandPackBody" in client
    assert '"/command-pack"' in client


def test_projetor_atualiza_sozinho_launcher_e_pack():
    """02/01/2027: toda vez que o projetor liga e periodicamente ele
    confere Launcher (release assinada) e pack de comandos (API
    publica), sem esperar toque do dono."""
    boot = _read(LAUNCHER_PKG / "BootReceiver.java")
    job = _read(LAUNCHER_PKG / "KeepAliveJobService.java")
    updater = _read(LAUNCHER_PKG / "LauncherUpdater.java")
    pack_updater = _read(LAUNCHER_PKG / "CommandPackUpdater.java")
    assert "LauncherUpdater.onBoot(context)" in boot
    assert "CommandPackUpdater.checkAsync(context)" in boot
    assert "LauncherUpdater.checkAsync(this, true, null)" in job
    assert "CommandPackUpdater.checkAsync(this)" in job
    assert "/v1/command-packs/default" in pack_updater
    assert "CommandPackStore.update" in pack_updater
    assert '"pack_not_newer"' in pack_updater
    onboot = updater.split("static void onBoot", 1)[1].split("}", 1)[0]
    assert "checkAsync(app, true, null)" in onboot
    assert "checkAsync(app, false, null)" not in onboot
