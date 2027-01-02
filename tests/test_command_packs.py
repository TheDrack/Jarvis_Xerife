from app.communication.command_packs import SEED_V1, payload_sha256, validate_pack

def test_seed_pause_media_key():
    assert validate_pack(SEED_V1) == []
    assert SEED_V1["commands"][0]["tecla"] == "play_pause"
    assert len(payload_sha256(SEED_V1)) == 64

def test_rejects_arbitrary():
    bad = {"commands": [{"id": "x", "frases": ["x"], "acao": "shell"}]}
    assert validate_pack(bad)
    bad2 = {"commands": [{"id": "x", "frases": ["x"],
                          "acao": "remote_key", "tecla": "power"}]}
    assert validate_pack(bad2)

def _automation(step):
    return {"commands": [{"id": "x", "frases": ["x"],
                          "acao": "automation", "passos": [step]}]}

def test_automation_steps_validate_fields():
    assert validate_pack(_automation(
        {"acao": "remote_key", "tecla": "power"}))
    assert validate_pack(_automation(
        {"acao": "volume_set", "percent": 101}))
    assert validate_pack(_automation(
        {"acao": "volume_set", "percent": True}))
    assert validate_pack(_automation(
        {"acao": "speak", "texto": ""}))
    assert validate_pack(_automation(
        {"acao": "automation", "passos": []}))
    assert validate_pack(_automation(
        {"acao": "remote_key", "tecla": "home"})) == []
    assert validate_pack(_automation(
        {"acao": "volume_set", "percent": 40})) == []
    assert validate_pack(_automation(
        {"acao": "speak", "texto": "Pronto"})) == []
