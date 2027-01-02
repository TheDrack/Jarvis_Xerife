from app.communication.dot.dot_envelope import *
KEY=b"test-only-key"
def guard():
    return DotGuard({"mobile-dot":Peer("mobile-dot",{"navigate","power"})},
                    hmac_verifier({"mobile-dot":KEY}))
def env(seq=1,typ="projector.key",ts=1000,nonce="n1"):
    return make("mobile-dot","hy320",seq,typ,{"key":"DPAD_CENTER"},hmac_signer(KEY),ts=ts,nonce=nonce)
def test_ok_and_replay_blocked():
    g=guard(); e=env(); assert g.check(e,"navigate",now=1000)==(True,"ok")
    assert g.check(e,"navigate",now=1000)[1]=="replay_seq"
def test_tamper_and_scope_and_stale_fail_closed():
    g=guard(); e=env(); e["payload"]={"key":"POWER"}
    assert g.check(e,"navigate",now=1000)[1]=="bad_signature"
    assert guard().check(env(),"media",now=1000)[1]=="scope_denied"
    assert guard().check(env(),"navigate",now=99999)[1]=="stale"
def test_power_needs_confirmation_and_revocation_wins():
    g=guard(); e=env(typ="projector.power_off")
    assert g.check(e,"power",now=1000)[1]=="confirmation_required"
    assert g.check(e,"power",now=1000,confirmed=True)==(True,"ok")
    g.peers["mobile-dot"].revoked=True
    assert g.check(env(seq=2,nonce="n2"),"navigate",now=1000)[1]=="unknown_or_revoked_peer"
