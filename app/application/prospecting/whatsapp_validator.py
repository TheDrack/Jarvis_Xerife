"""WhatsApp number validator for the Prospecto seller.

The seller's buyer phone numbers come from CNPJ data and are mostly
landlines. A landline may or may not have WhatsApp (WhatsApp Business can
be registered on a landline), so the seller cannot assume a phone number
is a WhatsApp number. This module validates, in layers, free-first:

- Layer 1 (heuristic, free, offline): format + line-type classification.
  A Brazilian mobile (DDD + 9 + 8 digits) almost always has WhatsApp.
  A landline (DDD + 8 digits) is "unknown" — the heuristic never claims
  a landline is invalid, because WhatsApp Business landlines exist.
- Layer 2 (API, optional): ProWebLook or WA Validator, when an API key is
  configured via environment. Definitive when it answers. No message is
  ever sent to the number.
- Layer 3 (manual, free, definitive): the wa.me link. The operator opens
  it; if WhatsApp opens a chat, the number has WhatsApp.

Evidence (11/12/2026, tested against 10 numbers with known ground truth):
plain HTTP on wa.me, api.whatsapp.com and web.whatsapp.com returns
identical content for numbers with and without WhatsApp — the validity
check happens client-side, so no server-side HTTP method can validate.
The official WhatsApp Cloud API has no lookup endpoint. Unofficial
libraries (Baileys ``onWhatsApp``, whatsapp-web.js ``getNumberId``) need
an authenticated session and risk banning the user's personal number, so
they are deliberately not used here.

The validator never sends a message. It only classifies (layer 1),
queries a validation API (layer 2) or prepares a link (layer 3). Only
validate numbers the operator has a legitimate basis to contact (the
Prospecto leads); no bulk collection outside that scope.
"""

from __future__ import annotations

import json
import os
import re
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass
from typing import Literal, Optional

WhatsAppStatus = Literal["valid", "invalid", "unknown", "error"]

# Ground-truth base rates from the 11/12/2026 validation of the 10 lot-1
# numbers (WA Validator API): 1 of 1 mobile valid, 1 of 9 landlines valid.
_MOBILE_VALID_CONFIDENCE = 0.85
_LANDLINE_VALID_CONFIDENCE = 0.11

_PROWEBLOOK_URL = "https://lookup.proweblook.com/api/v1/wavalidation"
_WAVALIDATOR_URL = "https://wavalidator.com/api/v1/validate/"
_DEFAULT_TIMEOUT_SECONDS = 30.0


@dataclass(frozen=True)
class WhatsAppCheck:
    """Result of validating one phone number for WhatsApp."""

    status: WhatsAppStatus
    confidence: float
    method: str
    line_type: str
    normalized_number: Optional[str] = None
    wa_me_url: Optional[str] = None
    reason: str = ""
    credits_remaining: Optional[int] = None


def normalize_number(raw: object) -> Optional[str]:
    """Normalize a phone number to E.164 digits (e.g. ``551124124422``).

    Accepts ``+55...``, ``55...`` or the national form; returns ``None``
    when the value is not a plausible Brazilian number. A national mobile
    is DDD + 9 + 8 digits (local part starts with 9); a national landline
    is DDD + 8 digits.
    """
    digits = "".join(ch for ch in str(raw or "") if ch.isdigit())
    if digits.startswith("00"):
        digits = digits[2:]
    if digits.startswith("55") and len(digits) in (12, 13):
        national = digits[2:]
    elif len(digits) in (10, 11):
        national = digits
    else:
        return None
    if len(national) == 10:
        ddd, local = national[:2], national[2:]
        if ddd.startswith("0") or local.startswith("0"):
            return None
        return "55" + national
    if len(national) == 11:
        ddd, local = national[:2], national[2:]
        if ddd.startswith("0") or not local.startswith("9"):
            return None
        return "55" + national
    return None


def line_type(normalized: str) -> str:
    """Classify a normalized Brazilian number: ``mobile`` or ``landline``."""
    local = normalized[4:]
    if len(local) == 9 and local.startswith("9"):
        return "mobile"
    if len(local) == 8:
        return "landline"
    return "unknown"


def wa_me_url(normalized: str) -> str:
    """Click-to-chat link for manual verification (free, definitive)."""
    return f"https://wa.me/{normalized}"


def check_heuristic(raw: object) -> WhatsAppCheck:
    """Layer 1: free, offline format + line-type classification.

    Mobile numbers are reported ``valid`` with confidence 0.85 (they
    almost always have WhatsApp, but this is a heuristic, not a proof).
    Landlines are reported ``unknown`` — never ``invalid`` — because a
    landline can carry WhatsApp Business.
    """
    normalized = normalize_number(raw)
    if normalized is None:
        return WhatsAppCheck(
            status="error",
            confidence=0.0,
            method="heuristic",
            line_type="unknown",
            reason="not a plausible Brazilian phone number",
        )
    kind = line_type(normalized)
    url = wa_me_url(normalized)
    if kind == "mobile":
        return WhatsAppCheck(
            status="valid",
            confidence=_MOBILE_VALID_CONFIDENCE,
            method="heuristic",
            line_type=kind,
            normalized_number=normalized,
            wa_me_url=url,
            reason=(
                "Brazilian mobile numbers almost always have WhatsApp; "
                "heuristic, not API-confirmed"
            ),
        )
    return WhatsAppCheck(
        status="unknown",
        confidence=_LANDLINE_VALID_CONFIDENCE,
        method="heuristic",
        line_type=kind,
        normalized_number=normalized,
        wa_me_url=url,
        reason=(
            "landline: may or may not have WhatsApp Business; "
            "confirm via API or by opening the wa.me link"
        ),
    )


def _api_error(normalized: str, kind: str, method: str, reason: str) -> WhatsAppCheck:
    return WhatsAppCheck(
        status="error",
        confidence=0.0,
        method=method,
        line_type=kind,
        normalized_number=normalized,
        wa_me_url=wa_me_url(normalized),
        reason=reason,
    )


def check_via_wavalidator(
    raw: object, *, api_key: str, timeout: float = _DEFAULT_TIMEOUT_SECONDS
) -> WhatsAppCheck:
    """Layer 2 (WA Validator): ``POST /api/v1/validate/``, 1 credit/check.

    Response ``status`` is ``valid`` (has WhatsApp), ``invalid`` (no
    WhatsApp) or ``error`` (check could not be completed, no credit
    charged). No message is sent to the number.
    """
    normalized = normalize_number(raw)
    if normalized is None:
        return WhatsAppCheck(
            status="error",
            confidence=0.0,
            method="wavalidator",
            line_type="unknown",
            reason="not a plausible Brazilian phone number",
        )
    kind = line_type(normalized)
    body = json.dumps({"phone_number": normalized}).encode("utf-8")
    request = urllib.request.Request(
        _WAVALIDATOR_URL,
        data=body,
        headers={
            "Authorization": f"Bearer {api_key}",
            "Content-Type": "application/json",
        },
        method="POST",
    )
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            payload = json.loads(response.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        return _api_error(
            normalized, kind, "wavalidator", f"WA Validator HTTP {exc.code}"
        )
    except (urllib.error.URLError, TimeoutError, json.JSONDecodeError) as exc:
        return _api_error(normalized, kind, "wavalidator", f"WA Validator error: {exc}")
    status = str(payload.get("status", "")).strip().lower()
    credits = payload.get("credits_remaining")
    if status == "valid":
        return WhatsAppCheck(
            status="valid",
            confidence=0.99,
            method="wavalidator",
            line_type=kind,
            normalized_number=normalized,
            wa_me_url=wa_me_url(normalized),
            reason="WA Validator: number registered on WhatsApp",
            credits_remaining=credits if isinstance(credits, int) else None,
        )
    if status == "invalid":
        return WhatsAppCheck(
            status="invalid",
            confidence=0.99,
            method="wavalidator",
            line_type=kind,
            normalized_number=normalized,
            wa_me_url=wa_me_url(normalized),
            reason="WA Validator: number not registered on WhatsApp",
            credits_remaining=credits if isinstance(credits, int) else None,
        )
    return _api_error(
        normalized,
        kind,
        "wavalidator",
        "WA Validator could not complete the check (no credit charged)",
    )


def check_via_proweblook(
    raw: object, *, api_key: str, timeout: float = _DEFAULT_TIMEOUT_SECONDS
) -> WhatsAppCheck:
    """Layer 2 (ProWebLook): ``GET /api/v1/wavalidation``.

    The free tier is 50 credits at signup (no card, never expire). The
    response carries ``numberstatus`` (whether the number exists on
    WhatsApp) and ``businessnumber`` (whether it is a business account).
    No message is sent to the number.
    """
    normalized = normalize_number(raw)
    if normalized is None:
        return WhatsAppCheck(
            status="error",
            confidence=0.0,
            method="proweblook",
            line_type="unknown",
            reason="not a plausible Brazilian phone number",
        )
    kind = line_type(normalized)
    query = urllib.parse.urlencode(
        {"api_key": api_key, "phone_number": f"+{normalized}"}
    )
    request = urllib.request.Request(f"{_PROWEBLOOK_URL}?{query}", method="GET")
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            payload = json.loads(response.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        return _api_error(
            normalized, kind, "proweblook", f"ProWebLook HTTP {exc.code}"
        )
    except (urllib.error.URLError, TimeoutError, json.JSONDecodeError) as exc:
        return _api_error(normalized, kind, "proweblook", f"ProWebLook error: {exc}")
    raw_status = str(payload.get("numberstatus", "")).strip().lower()
    if raw_status in ("exists", "valid", "true", "yes", "1"):
        return WhatsAppCheck(
            status="valid",
            confidence=0.99,
            method="proweblook",
            line_type=kind,
            normalized_number=normalized,
            wa_me_url=wa_me_url(normalized),
            reason="ProWebLook: number registered on WhatsApp",
        )
    if raw_status in ("not_exists", "notexists", "invalid", "false", "no", "0"):
        return WhatsAppCheck(
            status="invalid",
            confidence=0.99,
            method="proweblook",
            line_type=kind,
            normalized_number=normalized,
            wa_me_url=wa_me_url(normalized),
            reason="ProWebLook: number not registered on WhatsApp",
        )
    return _api_error(
        normalized,
        kind,
        "proweblook",
        f"ProWebLook returned an unrecognized numberstatus: {raw_status!r}",
    )


def validate_whatsapp(
    raw: object,
    *,
    api_key: Optional[str] = None,
    provider: str = "proweblook",
    timeout: float = _DEFAULT_TIMEOUT_SECONDS,
) -> WhatsAppCheck:
    """Validate one number for WhatsApp, free-first.

    Without an API key, only the heuristic layer runs: mobiles are
    reported ``valid`` (confidence 0.85) and landlines ``unknown``
    (confidence 0.11) — landlines are never called ``invalid`` without an
    API answer. With an API key, the configured provider is queried first
    and its answer wins; on API error the result falls back to the
    heuristic instead of failing the whole check.
    """
    normalized = normalize_number(raw)
    if normalized is None:
        return check_heuristic(raw)
    if api_key:
        if provider == "wavalidator":
            checked = check_via_wavalidator(
                normalized, api_key=api_key, timeout=timeout
            )
        else:
            checked = check_via_proweblook(
                normalized, api_key=api_key, timeout=timeout
            )
        if checked.status != "error":
            return checked
        fallback = check_heuristic(normalized)
        return WhatsAppCheck(
            status=fallback.status,
            confidence=fallback.confidence,
            method=f"{fallback.method}+{checked.method}-error",
            line_type=fallback.line_type,
            normalized_number=fallback.normalized_number,
            wa_me_url=fallback.wa_me_url,
            reason=f"{fallback.reason} (API check failed: {checked.reason})",
        )
    return check_heuristic(normalized)


def api_key_from_env(provider: str = "proweblook") -> Optional[str]:
    """Read an API key from the environment, if the operator configured one.

    ``PROWEBLOOK_API_KEY`` for ProWebLook, ``WAVALIDATOR_API_KEY`` for
    WA Validator. Keys live in the operator's environment, never in the
    repository.
    """
    name = (
        "WAVALIDATOR_API_KEY" if provider == "wavalidator" else "PROWEBLOOK_API_KEY"
    )
    value = os.environ.get(name, "").strip()
    return value or None


def default_check(
    api_key: Optional[str] = None, provider: str = "proweblook"
):
    """Build a ``whatsapp_check`` callable for ``run_seller``.

    Reads the API key from the environment when not given explicitly
    (``PROWEBLOOK_API_KEY`` / ``WAVALIDATOR_API_KEY``). Without a key the
    check runs the heuristic layer only: mobiles are ``valid`` and
    landlines ``unknown`` (never ``invalid``).
    """
    key = api_key if api_key is not None else api_key_from_env(provider)

    def check(raw: object) -> WhatsAppCheck:
        return validate_whatsapp(raw, api_key=key, provider=provider)

    return check


__all__ = [
    "WhatsAppCheck",
    "WhatsAppStatus",
    "api_key_from_env",
    "check_heuristic",
    "check_via_proweblook",
    "check_via_wavalidator",
    "default_check",
    "line_type",
    "normalize_number",
    "validate_whatsapp",
    "wa_me_url",
]
