"""Tests for the WhatsApp validator (free-first, layered).

Ground truth (11/12/2026, WA Validator API, lot 1): 2 of 10 numbers have
WhatsApp — SC Imóveis Agência Ingleses 554832391900 and ALL NATIONS
matriz 552135238000, both landlines. The other 8 are landlines without
WhatsApp. The heuristic layer cannot prove any of them (all 10 are
landlines); only an API or a manual wa.me check can.
"""

from __future__ import annotations

import io
import json
import urllib.error
from unittest import mock

import pytest

from app.application.prospecting.whatsapp_validator import (
    check_heuristic,
    check_via_proweblook,
    check_via_wavalidator,
    line_type,
    normalize_number,
    validate_whatsapp,
    wa_me_url,
)

# Ground truth from the 11/12/2026 WA Validator run (10 credits, saldo 0).
# Both valid numbers are LANDLINES: SC Imóveis Agência Ingleses
# (48) 3239-1900 and ALL NATIONS matriz (21) 3523-8000. All 10 numbers
# in the lot are landlines; there is no mobile in the ground truth.
VALID_LANDLINE_A = "554832391900"  # SC Imóveis Agência Ingleses
VALID_LANDLINE_B = "552135238000"  # ALL NATIONS matriz
INVALID_LANDLINES = (
    "551124124422",  # MINEXCO
    "554335218420",  # Atlas Schindler (plano)
    "554833695858",  # SC Imóveis matriz
    "554130907318",  # Porto a Porto
    "554840528001",  # ALL NATIONS filial
    "555132052555",  # JOAPE
    "554832412139",  # AVA 1
    "554833752719",  # AVA 2
)
ALL_GROUND_TRUTH = (VALID_LANDLINE_A, VALID_LANDLINE_B, *INVALID_LANDLINES)
# A genuine mobile (not in the ground truth) for the mobile path.
MOBILE_EXAMPLE = "5548991644519"


def test_normalize_number_accepts_international_and_national_forms():
    assert normalize_number("+551124124422") == "551124124422"
    assert normalize_number("551124124422") == "551124124422"
    assert normalize_number("(11) 2412-4422") == "551124124422"
    assert normalize_number("+55 (48) 99164-4519") == "5548991644519"
    assert normalize_number("5548991644519") == "5548991644519"


def test_normalize_number_rejects_implausible_values():
    assert normalize_number("") is None
    assert normalize_number("123") is None
    assert normalize_number("55112412442") is None  # too short
    assert normalize_number("5511241244222") is None  # too long
    assert normalize_number("+1 415 555 1234") is None  # not Brazilian
    assert normalize_number("(00) 1234-5678") is None  # DDD starts with 0


def test_line_type_distinguishes_mobile_from_landline():
    assert line_type(MOBILE_EXAMPLE) == "mobile"
    assert line_type(VALID_LANDLINE_A) == "landline"
    assert line_type("551124124422") == "landline"
    assert line_type("552135238000") == "landline"


def test_wa_me_url_is_the_manual_check_link():
    assert wa_me_url("551124124422") == "https://wa.me/551124124422"


def test_heuristic_marks_mobile_valid():
    check = check_heuristic(MOBILE_EXAMPLE)
    assert check.status == "valid"
    assert check.method == "heuristic"
    assert check.line_type == "mobile"
    assert check.normalized_number == MOBILE_EXAMPLE
    assert check.wa_me_url == f"https://wa.me/{MOBILE_EXAMPLE}"
    assert 0.0 < check.confidence < 1.0


def test_heuristic_returns_unknown_for_all_ground_truth_landlines():
    # All 10 ground-truth numbers are landlines (2 valid, 8 invalid).
    # The heuristic cannot tell them apart: a landline can carry WhatsApp
    # Business, so it honestly returns "unknown" for every one of them.
    # This is the heuristic's hard limit — landlines need an API or a
    # manual wa.me check.
    for number in ALL_GROUND_TRUTH:
        check = check_heuristic(number)
        assert check.status == "unknown", number
        assert check.line_type == "landline"
        assert check.wa_me_url == f"https://wa.me/{number}"


def test_heuristic_never_calls_a_landline_invalid():
    # The two valid landlines and the 8 invalid landlines must all come
    # back "unknown": a landline can carry WhatsApp Business, so the
    # heuristic cannot tell them apart without an API answer.
    for number in (VALID_LANDLINE_A, VALID_LANDLINE_B, *INVALID_LANDLINES):
        check = check_heuristic(number)
        assert check.status == "unknown", number
        assert check.line_type == "landline"
        assert check.wa_me_url == f"https://wa.me/{number}"


def test_heuristic_reports_format_errors():
    check = check_heuristic("not a number")
    assert check.status == "error"
    assert check.confidence == 0.0


def test_validate_without_api_key_uses_the_heuristic_only():
    assert validate_whatsapp(MOBILE_EXAMPLE).status == "valid"
    # Both valid landlines are "unknown" without an API key — the
    # heuristic cannot confirm a landline.
    assert validate_whatsapp(VALID_LANDLINE_A).status == "unknown"
    assert validate_whatsapp(VALID_LANDLINE_B).status == "unknown"
    assert validate_whatsapp(INVALID_LANDLINES[0]).status == "unknown"


def _urlopen_response(payload: dict):
    response = mock.MagicMock()
    response.read.return_value = json.dumps(payload).encode("utf-8")
    response.__enter__.return_value = response
    response.__exit__.return_value = False
    return response


def test_wavalidator_valid_and_invalid():
    with mock.patch(
        "app.application.prospecting.whatsapp_validator.urllib.request.urlopen",
        return_value=_urlopen_response(
            {"phone_number": "552135238000", "status": "valid", "credits_remaining": 9}
        ),
    ):
        check = check_via_wavalidator("552135238000", api_key="test-key")
    assert check.status == "valid"
    assert check.method == "wavalidator"
    assert check.confidence == 0.99
    assert check.credits_remaining == 9

    with mock.patch(
        "app.application.prospecting.whatsapp_validator.urllib.request.urlopen",
        return_value=_urlopen_response(
            {"phone_number": "551124124422", "status": "invalid", "credits_remaining": 8}
        ),
    ):
        check = check_via_wavalidator("551124124422", api_key="test-key")
    assert check.status == "invalid"
    assert check.confidence == 0.99


def test_wavalidator_error_becomes_error_status():
    with mock.patch(
        "app.application.prospecting.whatsapp_validator.urllib.request.urlopen",
        return_value=_urlopen_response({"phone_number": "551124124422", "status": "error"}),
    ):
        check = check_via_wavalidator("551124124422", api_key="test-key")
    assert check.status == "error"


def test_wavalidator_http_error_becomes_error_status():
    with mock.patch(
        "app.application.prospecting.whatsapp_validator.urllib.request.urlopen",
        side_effect=urllib.error.HTTPError("url", 402, "insufficient credits", {}, io.BytesIO(b"")),
    ):
        check = check_via_wavalidator("551124124422", api_key="test-key")
    assert check.status == "error"
    assert "402" in check.reason


def test_proweblook_valid_and_invalid():
    with mock.patch(
        "app.application.prospecting.whatsapp_validator.urllib.request.urlopen",
        return_value=_urlopen_response({"numberstatus": "exists", "businessnumber": True}),
    ):
        check = check_via_proweblook("552135238000", api_key="test-key")
    assert check.status == "valid"
    assert check.method == "proweblook"

    with mock.patch(
        "app.application.prospecting.whatsapp_validator.urllib.request.urlopen",
        return_value=_urlopen_response({"numberstatus": "not_exists", "businessnumber": False}),
    ):
        check = check_via_proweblook("551124124422", api_key="test-key")
    assert check.status == "invalid"


def test_validate_with_api_key_prefers_the_api_answer():
    with mock.patch(
        "app.application.prospecting.whatsapp_validator.urllib.request.urlopen",
        return_value=_urlopen_response({"numberstatus": "not_exists"}),
    ):
        # A landline the heuristic calls "unknown" is resolved by the API.
        check = validate_whatsapp(VALID_LANDLINE_B, api_key="test-key", provider="proweblook")
    assert check.status == "invalid"
    assert check.method == "proweblook"


def test_validate_falls_back_to_heuristic_when_the_api_errors():
    with mock.patch(
        "app.application.prospecting.whatsapp_validator.urllib.request.urlopen",
        side_effect=urllib.error.URLError("network down"),
    ):
        check = validate_whatsapp(MOBILE_EXAMPLE, api_key="test-key", provider="proweblook")
    # The API failed, so the heuristic answer stands (mobile -> valid).
    assert check.status == "valid"
    assert "proweblook" in check.method
    assert "API check failed" in check.reason
