"""Veredito determinístico da supervisão do DOT (29/12/2026)."""
from app.communication.dot.supervision import correlation_id, supervision_verdict


def _record(**over):
    base = {
        "heard": "abaixa o volume",
        "understood": "volume local",
        "answered": "Volume em 40 por cento.",
        "agent": "local",
        "outcome": "ok",
    }
    base.update(over)
    return base


def test_interacao_correta_ok():
    verdict = supervision_verdict(_record())
    assert verdict == {"status": "ok", "flags": []}


def test_sem_conexao_declarado_ok_e_flag():
    # Caso real 29/12/2026: cérebro lento virou "sem conexão".
    verdict = supervision_verdict(
        _record(
            heard="coloca desenho",
            understood="mídia via agente",
            answered="Sem conexão com o Jarvis.",
        )
    )
    assert verdict["status"] == "needs_correction"
    assert "falha_declarada_ok" in verdict["flags"]


def test_agente_falhou_e_resposta_vazia():
    verdict = supervision_verdict(_record(outcome="sem_agente", answered=""))
    assert "agente_falhou" in verdict["flags"]
    assert "resposta_vazia" in verdict["flags"]


def test_acao_sem_poscondicao():
    verdict = supervision_verdict(
        _record(
            heard="coloca Galinha Pintadinha",
            understood="mídia via agente",
            answered="Colocando.",
            action_proposed={"tipo": "play_media", "params": {"query": "Galinha Pintadinha"}},
        )
    )
    assert "acao_sem_poscondicao" in verdict["flags"]
    com_prova = supervision_verdict(
        _record(
            heard="coloca Galinha Pintadinha",
            understood="mídia via agente",
            answered="Colocando.",
            action_proposed={"tipo": "play_media", "params": {"query": "Galinha Pintadinha"}},
            postcondition="vídeo tocando no projetor",
        )
    )
    assert com_prova["status"] == "ok"


def test_sensivel_sem_confirmacao():
    verdict = supervision_verdict(
        _record(heard="desliga no power", understood="sensível:power", answered="Desligando.")
    )
    assert "sensivel_sem_confirmacao" in verdict["flags"]
    confirmado = supervision_verdict(
        _record(
            heard="desliga no power",
            understood="sensível confirmado",
            answered="Desligando.",
            sensitive_confirmed=True,
        )
    )
    assert "sensivel_sem_confirmacao" not in confirmado["flags"]


def test_divergencia_volume():
    verdict = supervision_verdict(
        _record(heard="abaixa o volume", understood="agente", answered="Pronto.")
    )
    assert "divergencia_volume" in verdict["flags"]


def test_correlation_id():
    assert correlation_id("abc-123") == "dot-supervision-abc-123"
