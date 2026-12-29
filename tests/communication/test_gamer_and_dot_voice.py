from app.communication.dot.gamer_mode import plan_on, should_auto_off, PhoneState, OWN_JOBS
from app.communication.dot.dot_voice_log import (VoiceRecord, redact, may_sync, prune_local,
                           append_correction, wake_accepted, route_agent)

def test_gamer_pauses_own_house_and_restores():
    p = plan_on({"dnd_policy", "usage_access", "battery_unrestricted", "autostart"},
                PhoneState())
    for job in OWN_JOBS:
        assert f"pause_own:{job}" in p.actions
        assert f"resume_own:{job}" in p.restore
    assert "dnd_on_except_calls" in p.actions
    assert "dnd_restore_previous" in p.restore
    assert not p.skipped

def test_gamer_without_grants_skips_honestly():
    p = plan_on(set(), PhoneState(wifi_band="2.4ghz", ping_p95_ms=80, temp_c=44))
    skipped = {a for a, _ in p.skipped}
    assert "dnd_on_except_calls" in skipped
    assert "auto_off_on_game_exit" in skipped
    assert any("2.4ghz" in w for w in p.warnings)
    assert any("ping" in w for w in p.warnings)
    assert any("throttle" in w for w in p.warnings)
    # Own house still pauses: no gate needed for that.
    assert "pause_own:downloads" in p.actions

def test_gamer_dnd_already_on_is_not_toggled():
    p = plan_on({"dnd_policy"}, PhoneState(dnd_on=True))
    assert "dnd_on_except_calls" not in p.actions
    assert should_auto_off(False, 0, False)
    assert should_auto_off(True, 0, True)
    assert not should_auto_off(True, 10, False)

def _rec(**kw):
    base = dict(ts=1_800_000_000, device="celular", heard="coloca desenho",
                understood="media.play", agent="local", answered="tocando",
                outcome="ok")
    return VoiceRecord(**{**base, **kw})

def test_sync_requires_consent_and_respects_private():
    assert may_sync(_rec(), consent_on=True)[0]
    assert not may_sync(_rec(), consent_on=False)[0]
    assert not may_sync(_rec(private=True), consent_on=True)[0]

def test_redaction_never_syncs_credential():
    r = _rec(heard="minha senha é abc123 e cpf 123.456.789-09",
             answered="token: xyz789 ligue 48 98435-9699")
    copy = r.synced_copy()
    blob = str(copy)
    for secret in ("abc123", "123.456.789-09", "xyz789", "98435-9699"):
        assert secret not in blob
    assert "[redigido]" in blob

def test_retention_and_correction_append_only():
    now = 1_800_000_000
    old = _rec(ts=now - 8 * 86400)
    many = [_rec(ts=now - i) for i in range(600)]
    kept = prune_local([old] + many, now)
    assert old not in kept and len(kept) == 500
    r = _rec()
    append_correction(r, "entendeu desenho, era música", by="Muse")
    assert r.heard == "coloca desenho"          # original intact
    assert r.corrections and "Muse" in r.corrections[0]

def test_wake_gate_and_agent_routing():
    assert wake_accepted(0.9, 5)[0]
    assert not wake_accepted(0.3, 5)[0]
    assert not wake_accepted(0.9, 0.5)[0]
    assert not wake_accepted(0.9, 5, scope="power", voice_id_ok=False)[0]
    assert wake_accepted(0.9, 5, scope="power", voice_id_ok=True)[0]
    assert route_agent(True, False, False)[0] == "local"
    assert route_agent(False, True, True)[0] == "Muse"
    assert route_agent(False, True, False)[0] == "mini"
    assert route_agent(False, False, False)[0] == "nenhum"
