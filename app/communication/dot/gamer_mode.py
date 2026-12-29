"""Modo Gamer contract (reference model, no device, no root).

Definition (Comandante, 29/12/2026): for when HE plays on the phone --
no stutter from unnecessary processes, no lag. Not a projector-control
mode. Without root/accessibility the Jarvis can only: quiet its own
house, hold radio/CPU awake, silence interruptions with one-time user
grants, and measure honestly. It cannot kill other apps reliably, set
CPU governor, force Wi-Fi band, or QoS the Claro router.

This model turns (permissions granted, current state) into an action
plan plus its exact inverse restore plan. Actions without their grant
are reported as skipped, never silently assumed.
"""
from __future__ import annotations
from dataclasses import dataclass, field

# One-time gates only he can grant in system screens.
GATES = {"dnd_policy", "usage_access", "battery_unrestricted",
         "autostart", "write_settings", "game_turbo_manual"}

# Jarvis's own heavy work: always pausable, no gate needed.
OWN_JOBS = ("ledger_poll", "downloads", "sync", "telemetry",
            "voice_brain_prefetch", "hud_render")

@dataclass
class PhoneState:
    dnd_on: bool = False
    wifi_band: str = "5ghz"          # measured, never forced
    ping_p95_ms: float | None = None
    temp_c: float | None = None
    game_package: str | None = None

@dataclass
class Plan:
    actions: list = field(default_factory=list)
    restore: list = field(default_factory=list)
    skipped: list = field(default_factory=list)   # (action, missing gate)
    warnings: list = field(default_factory=list)

def plan_on(grants: set, state: PhoneState) -> Plan:
    """One tap ON: snapshot first, every action carries its inverse."""
    p = Plan()
    # Own house: no gate, always.
    for job in OWN_JOBS:
        p.actions.append(f"pause_own:{job}")
        p.restore.append(f"resume_own:{job}")
    p.actions += ["trim_own_caches", "release_own_memory"]
    # Radio/CPU awake during play: normal permissions, no root.
    p.actions += ["wifi_lock_low_latency", "wake_lock_partial"]
    p.restore += ["release_wifi_lock", "release_wake_lock"]
    # Interruptions: needs DND policy access granted once by him.
    if "dnd_policy" in grants:
        if not state.dnd_on:
            p.actions.append("dnd_on_except_calls")
            p.restore.append("dnd_restore_previous")
    else:
        p.skipped.append(("dnd_on_except_calls", "dnd_policy"))
    # Auto-off when the game leaves foreground: needs usage access.
    if "usage_access" not in grants:
        p.skipped.append(("auto_off_on_game_exit", "usage_access"))
        p.warnings.append("sem usage_access: desligar é manual ou por timeout")
    if "battery_unrestricted" not in grants or "autostart" not in grants:
        p.warnings.append("HyperOS pode matar o Jarvis sem bateria livre + autostart")
    # Honest network: measure and warn, never pretend to force.
    if state.wifi_band != "5ghz":
        p.warnings.append(f"celular em {state.wifi_band}: lag provável, banda não forçável sem root")
    if state.ping_p95_ms is not None and state.ping_p95_ms > 50:
        p.warnings.append(f"ping p95 {state.ping_p95_ms:.0f} ms: rede é o gargalo, não o processo")
    if state.temp_c is not None and state.temp_c >= 42:
        p.warnings.append(f"{state.temp_c:.0f} °C: throttle térmico provável, pausa curta resolve mais que ajuste")
    return p

def should_auto_off(game_in_foreground: bool, idle_s: int,
                    screen_off: bool, timeout_s: int = 1800) -> bool:
    """Restore everything when play ends; never drain battery forgotten."""
    return screen_off or not game_in_foreground or idle_s >= timeout_s

# Explicitly NOT promised without root (declared, not attempted):
NOT_POSSIBLE = (
    "matar apps de terceiros de forma confiável",
    "governador de CPU/GPU ou clock fixo",
    "forçar banda/canal Wi-Fi do celular",
    "QoS/prioridade no roteador da Claro (conta não expõe)",
    "medir FPS de outro app",
)
