from types import SimpleNamespace
from unittest.mock import MagicMock

import pytest

from app.application.services.agent_message_service import (
    AgentMessageService,
    MessageLedgerUnavailable,
)

MESSAGE_ROW = {
    "message_id": "00000000-0000-0000-0000-000000000001",
    "sender_agent": "muse",
    "recipient_agent": "chatgpt",
    "project": "jarvis_xerife",
    "message_type": "PROPOSAL",
    "content": "Proposta de ledger.",
    "evidence": {},
    "correlation_id": None,
    "idempotency_key": None,
    "status": "active",
    "superseded_by": None,
    "superseded_at": None,
    "created_by": "owner-1",
    "owner_id": "owner-1",
    "created_at": "2026-12-08T00:00:00+00:00",
    "updated_at": "2026-12-08T00:00:00+00:00",
}


def _pg_service():
    engine = SimpleNamespace(dialect=SimpleNamespace(name="postgresql"))
    return AgentMessageService(engine)


def _mocked_connection(service, first=None, all_rows=None):
    connection = MagicMock()
    connection.execute.return_value.mappings.return_value.first.return_value = first
    connection.execute.return_value.mappings.return_value.all.return_value = all_rows or []
    transaction = MagicMock()
    transaction.__enter__.return_value = connection
    service.engine.begin = MagicMock(return_value=transaction)
    service.engine.connect = MagicMock(return_value=transaction)
    return connection


def test_ledger_rejects_sqlite_without_touching_database():
    engine = SimpleNamespace(dialect=SimpleNamespace(name="sqlite"))
    service = AgentMessageService(engine)
    with pytest.raises(MessageLedgerUnavailable):
        service.publish_message("muse", "PROPOSAL", "conteudo")
    with pytest.raises(MessageLedgerUnavailable):
        service.list_messages(owner_id="owner-1")


def test_invalid_message_type_rejected_before_database_call():
    service = _pg_service()
    service.engine.begin = MagicMock(side_effect=AssertionError("DB must not be called"))
    with pytest.raises(ValueError, match="message_type"):
        service.publish_message("muse", "RUMOR", "conteudo")


def test_empty_sender_rejected_before_database_call():
    service = _pg_service()
    service.engine.begin = MagicMock(side_effect=AssertionError("DB must not be called"))
    with pytest.raises(ValueError, match="sender_agent"):
        service.publish_message("  ", "PROPOSAL", "conteudo")


def test_content_length_rejected_before_database_call():
    service = _pg_service()
    service.engine.begin = MagicMock(side_effect=AssertionError("DB must not be called"))
    with pytest.raises(ValueError, match="content"):
        service.publish_message("muse", "PROPOSAL", "x" * 16001)


def test_evidence_must_be_a_json_object():
    service = _pg_service()
    service.engine.begin = MagicMock(side_effect=AssertionError("DB must not be called"))
    with pytest.raises(ValueError, match="evidence"):
        service.publish_message("muse", "PROPOSAL", "conteudo", evidence=["not", "an object"])


def test_secret_like_content_rejected_before_database_call():
    service = _pg_service()
    service.engine.begin = MagicMock(side_effect=AssertionError("DB must not be called"))
    with pytest.raises(ValueError, match="credential"):
        service.publish_message(
            "muse", "PROPOSAL", "use a chave sk-abcdefghij1234567890abcd para testar"
        )
    with pytest.raises(ValueError, match="credential"):
        service.publish_message(
            "muse",
            "PROPOSAL",
            "conteudo limpo",
            evidence={"token": "jarvisw_abcdefghij1234567890"},
        )


def test_publish_inserts_with_idempotency_conflict_clause():
    service = _pg_service()
    connection = _mocked_connection(service, first=MESSAGE_ROW)

    published = service.publish_message(
        "muse",
        "PROPOSAL",
        "Proposta de ledger.",
        recipient_agent="chatgpt",
        correlation_id="corr-1",
        idempotency_key="key-1",
        owner_id="owner-1",
    )

    assert published["message_id"] == MESSAGE_ROW["message_id"]
    statement = str(connection.execute.call_args.args[0])
    params = connection.execute.call_args.args[1]
    assert "jarvis_agent_message_ledger" in statement
    assert "on conflict (idempotency_key)" in statement
    assert "do nothing" in statement.lower()
    assert params["sender_agent"] == "muse"
    assert params["recipient_agent"] == "chatgpt"
    assert params["message_type"] == "PROPOSAL"
    assert params["correlation_id"] == "corr-1"
    assert params["idempotency_key"] == "key-1"
    assert params["owner_id"] == "owner-1"


def test_publish_idempotency_conflict_with_other_owner_is_refused():
    service = _pg_service()
    # No row returned by the ON CONFLICT ... WHERE owner matches branch:
    # the key belongs to another owner.
    _mocked_connection(service, first=None)
    with pytest.raises(PermissionError, match="idempotency_key"):
        service.publish_message(
            "muse", "PROPOSAL", "conteudo", idempotency_key="key-1", owner_id="owner-2"
        )


def test_list_validates_limit_and_type_before_database_call():
    service = _pg_service()
    service.engine.connect = MagicMock(side_effect=AssertionError("DB must not be called"))
    with pytest.raises(ValueError, match="limit"):
        service.list_messages(owner_id="owner-1", limit=0)
    with pytest.raises(ValueError, match="message_type"):
        service.list_messages(owner_id="owner-1", message_type="RUMOR")
    with pytest.raises(ValueError, match="status"):
        service.list_messages(owner_id="owner-1", status="deleted")


def test_list_is_owner_scoped_and_broadcast_is_visible_to_recipient():
    service = _pg_service()
    connection = _mocked_connection(service, all_rows=[MESSAGE_ROW])

    messages = service.list_messages(owner_id="owner-1", recipient_agent="chatgpt")

    assert messages == [MESSAGE_ROW]
    statement = str(connection.execute.call_args.args[0])
    params = connection.execute.call_args.args[1]
    assert "owner_id is not distinct from :owner_id" in statement
    assert "(recipient_agent = :recipient_agent OR recipient_agent IS NULL)" in statement
    assert params["owner_id"] == "owner-1"
    assert params["recipient_agent"] == "chatgpt"


def test_get_message_rejects_invalid_uuid():
    service = _pg_service()
    service.engine.connect = MagicMock(side_effect=AssertionError("DB must not be called"))
    with pytest.raises(ValueError, match="message_id"):
        service.get_message("not-a-uuid", owner_id="owner-1")


def test_supersede_rejects_self_reference():
    service = _pg_service()
    service.engine.begin = MagicMock(side_effect=AssertionError("DB must not be called"))
    with pytest.raises(ValueError, match="superseded_by"):
        service.supersede_message(
            "00000000-0000-0000-0000-000000000001",
            owner_id="owner-1",
            superseded_by="00000000-0000-0000-0000-000000000001",
        )


def test_supersede_rejects_unknown_replacement():
    service = _pg_service()
    _mocked_connection(service, first=None)
    with pytest.raises(ValueError, match="superseded_by"):
        service.supersede_message(
            "00000000-0000-0000-0000-000000000001",
            owner_id="owner-1",
            superseded_by="00000000-0000-0000-0000-000000000002",
        )


def test_supersede_returns_none_when_message_is_missing_or_already_superseded():
    service = _pg_service()
    _mocked_connection(service, first=None)
    assert (
        service.supersede_message(
            "00000000-0000-0000-0000-000000000001", owner_id="owner-1"
        )
        is None
    )


def test_supersede_updates_status_only():
    service = _pg_service()
    superseded = dict(MESSAGE_ROW, status="superseded")
    connection = _mocked_connection(service, first=superseded)

    result = service.supersede_message(
        "00000000-0000-0000-0000-000000000001", owner_id="owner-1"
    )

    assert result is not None
    assert result["status"] == "superseded"
    assert result["content"] == MESSAGE_ROW["content"]
    statement = str(connection.execute.call_args.args[0])
    assert "set status = 'superseded'" in statement
    assert "content" not in statement.split("set status")[1].split("where")[0]


def test_list_returns_latest_limited_window_in_chronological_order():
    service = _pg_service()
    newer = dict(
        MESSAGE_ROW,
        message_id="00000000-0000-0000-0000-000000000002",
        created_at="2026-12-08T00:00:02+00:00",
    )
    older = dict(
        MESSAGE_ROW,
        message_id="00000000-0000-0000-0000-000000000001",
        created_at="2026-12-08T00:00:01+00:00",
    )
    connection = _mocked_connection(service, all_rows=[newer, older])

    messages = service.list_messages(owner_id="owner-1", limit=2)

    assert [message["message_id"] for message in messages] == [older["message_id"], newer["message_id"]]
    statement = str(connection.execute.call_args.args[0]).lower()
    assert "order by created_at desc, message_id desc" in statement


def test_list_with_since_returns_oldest_page_in_chronological_order():
    service = _pg_service()
    older = dict(
        MESSAGE_ROW,
        message_id="00000000-0000-0000-0000-000000000001",
        created_at="2026-12-08T00:00:01+00:00",
    )
    newer = dict(
        MESSAGE_ROW,
        message_id="00000000-0000-0000-0000-000000000002",
        created_at="2026-12-08T00:00:02+00:00",
    )
    # The fake database returns the first row selected by ORDER BY + LIMIT.
    connection = _mocked_connection(service, all_rows=[older])

    messages = service.list_messages(
        owner_id="owner-1",
        since="2026-12-08T00:00:00+00:00",
        limit=1,
    )

    assert [message["message_id"] for message in messages] == [older["message_id"]]
    statement = str(connection.execute.call_args.args[0]).lower()
    assert "order by created_at asc, message_id asc" in statement


def _published_evidence(service, connection, *args, **kwargs):
    import json

    service.publish_message(*args, **kwargs)
    return json.loads(connection.execute.call_args.args[1]["evidence"])


def test_result_without_evidence_is_marked_rejected_not_blocked():
    service = _pg_service()
    connection = _mocked_connection(service, first=MESSAGE_ROW)
    evidence = _published_evidence(
        service, connection, "muse", "RESULT", "Fiz tudo, confia.",
        owner_id="owner-1",
    )
    assert evidence["assessment"]["status"] == "rejected"
    assert evidence["assessment"]["executor"] == "muse"


def test_result_with_independent_evidence_is_verified():
    service = _pg_service()
    connection = _mocked_connection(service, first=MESSAGE_ROW)
    evidence = _published_evidence(
        service, connection, "muse", "RESULT", "PR mesclada.",
        evidence={"pr": 952, "ci": "3 checks verdes"},
        owner_id="owner-1",
    )
    assert evidence["assessment"]["status"] == "verified"
    assert evidence["assessment"]["basis"] == "independent_evidence"


def test_result_with_distinct_assessor_is_verified():
    service = _pg_service()
    connection = _mocked_connection(service, first=MESSAGE_ROW)
    evidence = _published_evidence(
        service, connection, "muse", "RESULT", "Trabalho entregue.",
        evidence={"assessor": "chatgpt", "evidence_refs": ["relatorio"]},
        owner_id="owner-1",
    )
    assert evidence["assessment"]["status"] == "verified"
    assert evidence["assessment"]["assessor"] == "chatgpt"


def test_result_self_assessment_is_overwritten_never_trusted():
    service = _pg_service()
    connection = _mocked_connection(service, first=MESSAGE_ROW)
    evidence = _published_evidence(
        service, connection, "muse", "RESULT", "Sucesso garantido.",
        evidence={
            "assessor": "muse",
            "evidence_refs": ["minha palavra"],
            "assessment": {"status": "verified", "basis": "distinct_assessor"},
        },
        owner_id="owner-1",
    )
    assert evidence["assessment"]["status"] == "unverified"
    assert evidence["assessment"]["basis"] == "self_declaration"


def test_non_result_evidence_is_not_stamped():
    service = _pg_service()
    connection = _mocked_connection(service, first=MESSAGE_ROW)
    evidence = _published_evidence(
        service, connection, "muse", "PROPOSAL", "Proposta.",
        evidence={"pr": 952},
        owner_id="owner-1",
    )
    assert evidence == {"pr": 952}


def test_list_and_get_with_absent_owner_use_null_scope():
    service = _pg_service()
    connection = _mocked_connection(service, all_rows=[MESSAGE_ROW])

    messages = service.list_messages(owner_id=None, visible_to_agent="claude")

    assert messages == [MESSAGE_ROW]
    statement = str(connection.execute.call_args.args[0])
    params = connection.execute.call_args.args[1]
    # IS NOT DISTINCT FROM with a NULL bind matches owner_id IS NULL
    # rows only; visibility stays bound to the agent.
    assert "owner_id is not distinct from :owner_id" in statement
    assert params["owner_id"] is None
    assert params["visible_to_agent"] == "claude"

    connection = _mocked_connection(service, first=MESSAGE_ROW)
    message = service.get_message(MESSAGE_ROW["message_id"], owner_id=None)
    assert message == MESSAGE_ROW
    statement = str(connection.execute.call_args.args[0])
    params = connection.execute.call_args.args[1]
    assert "owner_id is not distinct from :owner_id" in statement
    assert params["owner_id"] is None
