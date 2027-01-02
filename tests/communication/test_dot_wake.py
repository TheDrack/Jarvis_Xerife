"""Testes do núcleo DOT wake word. Estilo pytest, asserts puros
(sem fixtures): rodam na suíte do repo onde houver pytest e também
por harness stdlib. Nenhuma rede, credencial ou dependência pesada."""
from app.communication.dot.adapters import NullVoiceId, OpenWakeWordDetector
from app.communication.dot.core import DotCore, ExecResult, State, route_agent
from app.communication.dot.parser_ptbr import parse, parse_percent


# --- fakes injetáveis -------------------------------------------------------
class FakeDetector:
    """Score alto só no frame marcador da wake."""
    def __init__(self, conf=0.9):
        self.conf, self.seen = conf, []

    def score(self, frame):
        self.seen.append(frame)
        return self.conf if frame == b"WAKE" else 0.1


class FakeSTT:
    def __init__(self, text):
        self.text, self.calls = text, []

    def transcribe(self, frames):
        self.calls.append(list(frames))
        return self.text


class FakeExecutor:
    def __init__(self, ok=True):
        self.ok, self.calls = ok, []

    def execute(self, intent):
        self.calls.append(intent)
        return ExecResult(self.ok, f"feito: {intent.method_id}")


class FakeTTS:
    def __init__(self):
        self.spoken = []

    def speak(self, text, device):
        self.spoken.append((text, device))


class FakeAgent:
    def __init__(self, up=True, answer="resposta do agente"):
        self.up, self.answer, self.asked = up, answer, []

    def available(self):
        return self.up

    def ask(self, text):
        self.asked.append(text)
        return self.answer


class FakeClock:
    def __init__(self):
        self.now = 1_800_000_000.0

    def __call__(self):
        return self.now


def make_core(text, **kw):
    clock = kw.pop("clock", FakeClock())
    parts = dict(detector=FakeDetector(), stt=FakeSTT(text),
                 executor=FakeExecutor(), tts=FakeTTS(), clock=clock)
    parts.update(kw)
    return DotCore(**parts), parts


def utter(core, frames=(b"fala1", b"fala2")):
    events = list(core.feed_frame(b"WAKE"))
    for f in frames:
        events += core.feed_frame(f)
    events += core.feed_frame(b"")          # fim da fala
    return events


# --- parser: as três falas do Comandante + volume percentual ----------------
def test_parse_coloca_desenho_e_abaixa_volume():
    r = parse("Hey Jarvis, coloca desenho e abaixa volume")
    assert [i.kind for i in r.intents] == ["media.play", "volume.down"]
    assert r.intents[0].slots["query"] == "desenho"
    assert all(i.crystallized and not i.requires_agent for i in r.intents)


def test_parse_abre_curriculo_e_carteira():
    r = parse("abre currículo e carteira de trabalho")
    assert [i.method_id for i in r.intents] == [
        "document.open:curriculo", "document.open:carteira_trabalho"]
    assert all(i.scope == "navigate" for i in r.intents)


def test_parse_explica_projeto_vai_para_agente():
    r = parse("explica o projeto Jarvis")
    assert len(r.intents) == 1
    i = r.intents[0]
    assert i.kind == "agent.explain" and i.requires_agent
    assert not i.crystallized and "projeto jarvis" in i.slots["topic"]


def test_parse_volume_percentual_digito_e_palavra():
    assert parse("coloca o volume em 30%").intents[0].slots == {"percent": 30}
    assert parse("volume em trinta por cento").intents[0].slots == {"percent": 30}
    r = parse("abaixa o volume pra quarenta e cinco por cento")
    assert [i.kind for i in r.intents] == ["volume.set"]   # "e cinco" não quebra
    assert r.intents[0].slots == {"percent": 45}
    assert parse_percent("volume em 150%") == 100          # clamp honesto
    assert parse("aumenta o volume").intents[0].kind == "volume.up"
    assert parse("deixa no mudo").intents[0].kind == "volume.mute"


def test_parse_sensivel_e_privado_e_desconhecido():
    assert parse("desliga o projetor").intents[0].sensitive
    d = parse("manda pro claude revisar o ledger")
    assert d.intents[0].kind == "agent.dispatch" and d.intents[0].sensitive
    assert parse("coloca desenho, isso não sobe").private is True
    u = parse("faz aquela coisa lá")
    assert u.intents[0].kind == "unknown" and u.intents[0].requires_agent


# --- máquina de estados / privacidade pré-wake -------------------------------
def test_nenhum_audio_sai_antes_da_wake():
    core, p = make_core("coloca desenho")
    for frame in (b"conversa", b"da", b"familia"):
        assert core.feed_frame(frame) == []
    assert core.state is State.IDLE
    assert p["stt"].calls == [] and p["executor"].calls == []
    assert p["tts"].spoken == [] and core.records == []
    utter(core)
    # STT só recebeu frames pós-wake; nem o frame da wake entrou.
    assert p["stt"].calls == [[b"fala1", b"fala2"]]


def test_wake_abaixo_do_limiar_e_cooldown():
    core, p = make_core("coloca desenho", detector=FakeDetector(conf=0.3))
    assert core.feed_frame(b"WAKE") == [] and core.state is State.IDLE

    clock = FakeClock()
    core, p = make_core("coloca desenho", clock=clock)
    utter(core)
    clock.now += 0.5                        # dentro do cooldown de 2 s
    ev = core.feed_frame(b"WAKE")
    assert ev and ev[0].kind == "rejected" and core.state is State.IDLE
    clock.now += 2.0
    assert core.feed_frame(b"WAKE")[0].kind == "wake"


def test_fluxo_completo_desenho_e_volume_local():
    core, p = make_core("coloca desenho e abaixa volume")
    events = utter(core)
    assert [i.kind for i in p["executor"].calls] == ["media.play", "volume.down"]
    assert core.state is State.IDLE
    rec = events[-1].record
    assert rec.agent == "local" and rec.outcome == "ok"
    assert rec.understood == "media.play:desenho+volume.down"
    assert rec.device == "celular" and len(p["tts"].spoken) == 1


def test_fluxo_documentos_na_ordem():
    core, p = make_core("abre currículo e carteira de trabalho")
    utter(core)
    assert [i.slots["doc"] for i in p["executor"].calls] == [
        "curriculo", "carteira_trabalho"]


# --- roteamento honesto de agente --------------------------------------------
def test_explica_sem_agente_enfileira_sem_fingir():
    core, p = make_core("explica o projeto Jarvis")
    rec = utter(core)[-1].record
    assert rec.agent == "nenhum" and rec.outcome == "sem_agente"
    assert "enfileirei" in rec.answered and p["executor"].calls == []


def test_explica_prefere_claude_depois_mini():
    claude, mini = FakeAgent(answer="sou o Muse"), FakeAgent(answer="sou o mini")
    core, _ = make_core("explica o projeto Jarvis", claude=claude, mini=mini)
    rec = utter(core)[-1].record
    assert rec.agent == "Muse" and rec.answered == "sou o Muse"
    assert mini.asked == []

    core, _ = make_core("explica o projeto Jarvis",
                        claude=FakeAgent(up=False), mini=FakeAgent())
    assert utter(core)[-1].record.agent == "mini"
    assert route_agent(True, False, False)[0] == "local"
    assert route_agent(False, False, False)[0] == "nenhum"


def test_cristalizado_nao_chama_agente():
    claude = FakeAgent()
    core, _ = make_core("coloca desenho", claude=claude)
    utter(core)
    assert claude.asked == []               # método cristalizado primeiro


# --- Voice ID fail-closed ------------------------------------------------------
def test_power_sem_voice_id_recusa_e_nao_executa():
    core, p = make_core("desliga o projetor")          # sem verificador
    rec = utter(core)[-1].record
    assert rec.outcome == "recusado" and p["executor"].calls == []

    core, p = make_core("desliga o projetor", voice_id=NullVoiceId())
    assert utter(core)[-1].record.outcome == "recusado"
    assert p["executor"].calls == []


def test_power_com_voice_id_ok_executa_e_erro_fecha():
    class Yes:
        def verify(self, frames):
            return True

    class Boom:
        def verify(self, frames):
            raise RuntimeError("mic falhou")

    core, p = make_core("desliga o projetor", voice_id=Yes())
    assert utter(core)[-1].record.outcome == "ok"
    assert [i.kind for i in p["executor"].calls] == ["projector.power_off"]

    core, p = make_core("desliga o projetor", voice_id=Boom())
    assert utter(core)[-1].record.outcome == "recusado"
    assert p["executor"].calls == []


def test_composto_sensivel_recusado_nao_bloqueia_o_resto():
    core, p = make_core("coloca desenho e desliga o projetor")
    rec = utter(core)[-1].record
    assert [i.kind for i in p["executor"].calls] == ["media.play"]
    assert rec.outcome == "recusado" and "feito" in rec.answered


# --- um aparelho por vez + registro redigido ----------------------------------
def test_resposta_num_aparelho_por_vez():
    class ReentrantTTS(FakeTTS):
        core = None
        inner = "não tentou"

        def speak(self, text, device):
            super().speak(text, device)
            # tentativa de falar no outro aparelho ao mesmo tempo
            self.inner = self.core.speaker.speak("sobreposição")

    tts = ReentrantTTS()
    core, _ = make_core("coloca desenho", tts=tts)
    tts.core = core
    utter(core)
    assert tts.inner is None                # árbitro barrou a sobreposição
    assert [d for _t, d in tts.spoken] == ["celular"]


def test_prioridade_projetor_quando_celular_fora():
    core, p = make_core("coloca desenho", speaker_devices=("projetor",))
    rec = utter(core)[-1].record
    assert rec.device == "projetor"


def test_registro_texto_redigido_e_privado():
    sink = []
    core, _ = make_core("coloca desenho, isso não sobe",
                        log_sink=sink.append)
    rec = utter(core)[-1].record
    assert rec.private is True and sink == [rec]
    assert "isso" not in rec.understood

    core, _ = make_core("explica minha senha é abc123",
                        claude=FakeAgent(answer="token: xyz789"))
    rec = utter(core)[-1].record
    blob = str(rec.synced_copy())
    assert "abc123" not in blob and "xyz789" not in blob
    assert "[redigido]" in blob


def test_falha_do_executor_e_declarada():
    core, _ = make_core("coloca desenho", executor=FakeExecutor(ok=False))
    rec = utter(core)[-1].record
    assert rec.outcome == "falhou" and core.state is State.IDLE


def test_adapter_openwakeword_ausente_falha_claro_sem_nuvem():
    try:
        import openwakeword  # noqa: F401
    except ImportError:
        try:
            OpenWakeWordDetector("hey_jarvis.onnx")
            raise AssertionError("devia falhar sem a lib")
        except RuntimeError as exc:
            assert "sem fallback de nuvem" in str(exc)
