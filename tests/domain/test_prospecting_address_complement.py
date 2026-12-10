"""Regression: ProspectCompany.address_complement must accept real Receita
fixed-width values.

The Receita CNPJ CSV pads free-text fields with spaces to a fixed width.
`address_complement` arrives with long runs of internal whitespace
(e.g. 'SALA  504               ...    COND  TECHNO TOWERS'), which made a
real campaign run fail with a Pydantic max_length=120 validation error
even though the meaningful content is far shorter. The model must collapse
internal whitespace runs before applying the length bound, so real data
validates and the stored value is clean.
"""

from datetime import datetime, timezone

import pytest
from pydantic import ValidationError

from app.domain.prospecting.contracts import ProspectCompany, ProspectEvidence


def _evidence() -> ProspectEvidence:
    return ProspectEvidence(
        source_id="receita_federal_cnpj_open_data",
        source_name="Receita Federal CNPJ open data",
        source_type="public_registry",
        url="https://www.gov.br/receitafederal/pt-br/acesso-a-informacao/dados-abertos/cadastros/cnpj",
        license_or_terms="CC-BY, attribute the Receita Federal.",
        supports_fields=("company_name", "city"),
        collected_at=datetime(2026, 11, 17, tzinfo=timezone.utc),
    )


def _company(**kwargs) -> ProspectCompany:
    base = {
        "company_name": "Example Industrial Ltda",
        "city": "São José",
        "state": "SC",
        "country": "BR",
        "evidence": (_evidence(),),
    }
    base.update(kwargs)
    return ProspectCompany(**base)


def test_padded_address_complement_is_normalized_and_accepted():
    """Real fixed-width padding must not fail validation."""
    padded = "SALA  504               ANDAR  2               COND  TECHNO TOWERS"
    assert len(padded) > 60

    company = _company(address_complement=padded)

    assert company.address_complement == "SALA 504 ANDAR 2 COND TECHNO TOWERS"


def test_longest_real_complement_is_accepted_after_collapsing():
    """The longest complemento in the SC base (156 chars, mostly padding)
    must validate once whitespace is collapsed."""
    padded = (
        "      SUC                 SALA  5 E 6                     "
        "PISO TERREO               SHOPPING                  VIA CATARINA"
    )
    assert len(padded) > 120

    company = _company(address_complement=padded)

    assert company.address_complement == (
        "SUC SALA 5 E 6 PISO TERREO SHOPPING VIA CATARINA"
    )
    assert len(company.address_complement) <= 120


def test_genuinely_long_complement_is_still_rejected():
    """After collapsing, a complement longer than the bound is still invalid."""
    long_value = " ".join(["SALA"] * 60)  # ~300 chars even collapsed
    assert len(long_value) > 200

    with pytest.raises(ValidationError):
        _company(address_complement=long_value)


def test_address_complement_none_and_short_values_unchanged():
    assert _company(address_complement=None).address_complement is None
    assert _company(address_complement="SALA 504").address_complement == "SALA 504"
