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
