from datetime import UTC, datetime, timedelta

from app.adapters.infrastructure.prospecting.osint_evidence_store import (
    SQLiteOSINTEvidenceStore,
)
from app.application.prospecting.field_verification import (
    CnpjWsPublicProvider,
    assess_field_observations,
    normalize_field_value,
)

NOW = datetime(2026, 11, 18, 12, tzinfo=UTC)


def observation(
    *,
    value=" +5548999999999 ",
    source_id="receita_federal_cnpj_open_data",
    source_family="public_registry",
    observed_at=NOW,
    source_updated_at=None,
    metadata=None,
    field_name="phone",
):
    return {
        "company_id": "12345678000190",
        "establishment_id": "12345678000190",
        "field_name": field_name,
        "normalized_value": normalize_field_value(field_name, value),
        "source_value": value,
        "source_id": source_id,
        "source_name": source_id,
        "source_family": source_family,
        "source_url": "https://example.com/source",
        "observed_at": observed_at.isoformat(),
        "source_updated_at": source_updated_at.isoformat()
        if source_updated_at
        else None,
        "confidence": 0.7,
        "verification_method": "registry_snapshot",
        "metadata": metadata or {"freshness_basis": "observation_time"},
    }


def test_conflicting_current_values_are_preserved_without_auto_winner():
    records = [
        observation(value="São José", field_name="city"),
        observation(
            value="Florianópolis",
            source_id="company_website",
            source_family="company_published",
            source_updated_at=NOW - timedelta(days=1),
            field_name="city",
        ),
    ]
    result = assess_field_observations("city", records, now=NOW)
    assert result["status"] == "conflict"
    assert {item["value"] for item in result["candidates"]} == {
        "sao jose",
        "florianopolis",
    }
    assert result["recommended_value"] is None
    assert result["automatic_replacement_allowed"] is False


def test_same_value_from_independent_sources_is_corroborated():
    records = [
        observation(),
        observation(
            source_id="company_website",
            source_family="company_published",
            source_updated_at=NOW - timedelta(days=1),
        ),
    ]

    result = assess_field_observations("phone", records, now=NOW)

    assert result["status"] == "corroborated"
    assert result["recommended_value"] == "+5548999999999"
    assert result["independent_source_families"] == 2
    details = result["candidates"][0]["source_details"]
    assert {item["source_id"] for item in details} == {
        "receita_federal_cnpj_open_data",
        "company_website",
    }
    assert all(item["source_url"] for item in details)


def test_cnpjws_and_receita_are_not_counted_as_independent_sources():
    records = [
        observation(),
        observation(
            source_id="cnpjws_public_api",
            source_family="public_registry",
            source_updated_at=NOW - timedelta(days=2),
        ),
    ]

    result = assess_field_observations("phone", records, now=NOW)

    assert result["status"] == "same_family_multiple_observations"
    assert result["independent_source_families"] == 1


def test_old_phone_is_marked_stale():
    records = [
        observation(
            observed_at=NOW - timedelta(days=200),
            source_updated_at=NOW - timedelta(days=200),
        )
    ]

    result = assess_field_observations("phone", records, now=NOW)

    assert result["status"] == "stale"
    assert result["recommended_value"] is None


def test_field_observation_store_is_append_only_and_deduplicates_identical_evidence(
    tmp_path,
):
    store = SQLiteOSINTEvidenceStore(tmp_path / "fields.sqlite3")
    item = observation()
    assert store.add_field_observation(**item) is True
    assert store.add_field_observation(**item) is False
    records = store.list_field_observations("12345678000190")
    assert len(records) == 1
    assert records[0]["normalized_value"] == "+5548999999999"
    store.close()


def test_phone_and_email_normalization_is_field_specific():
    assert normalize_field_value("phone", "(48) 99999-9999") == "+5548999999999"
    assert (
        normalize_field_value("email", " Vendas@Example.COM ") == "vendas@example.com"
    )
    assert normalize_field_value("postal_code", "88.010-100") == "88010100"


def test_cnpjws_provider_extracts_only_establishment_fields_and_source_date():
    class Response:
        status_code = 200

        def json(self):
            return {
                "razao_social": "Example Industrial Ltda",
                "socios": [{"nome": "PERSONAL DATA MUST NOT BE READ"}],
                "estabelecimento": {
                    "cnpj": "12345678000190",
                    "atualizado_em": "2026-11-10T00:00:00Z",
                    "ddd1": "48",
                    "telefone1": "999999999",
                    "email": "CONTATO@EXAMPLE.COM",
                    "logradouro": "Rua Industrial",
                    "numero": "10",
                    "bairro": "Centro",
                    "cep": "88010100",
                    "cidade": {"nome": "Florianópolis"},
                    "estado": {"sigla": "SC"},
                    "situacao_cadastral": "Ativa",
                },
            }

    class HTTP:
        def get(self, url, **kwargs):
            assert url.endswith("/12345678000190")
            return Response()

    provider = CnpjWsPublicProvider(HTTP(), min_interval_seconds=21)
    records = provider.fetch("12345678000190", now=NOW)

    assert records["fields"]["phone"] == "+5548999999999"
    assert records["fields"]["email"] == "CONTATO@EXAMPLE.COM"
    assert records["fields"]["postal_code"] == "88010100"
    assert records["fields"]["city"] == "Florianópolis"
    assert records["fields"]["state"] == "SC"
    assert records["source_updated_at"] == "2026-11-10T00:00:00+00:00"
    assert "socios" not in str(records)


def test_cnpjws_429_is_not_retried_immediately():
    class Response:
        status_code = 429

    class HTTP:
        calls = 0

        def get(self, url, **kwargs):
            self.calls += 1
            return Response()

    http = HTTP()
    provider = CnpjWsPublicProvider(http, min_interval_seconds=21)

    result = provider.fetch("12345678000190", now=NOW)

    assert result == {}
    assert http.calls == 1


def test_receita_snapshot_import_keeps_month_and_provenance(tmp_path):
    import csv

    source = tmp_path / "contacts.csv"
    with source.open("w", encoding="utf-8", newline="") as handle:
        writer = csv.DictWriter(
            handle,
            fieldnames=[
                "cnpj",
                "empresa",
                "cidade",
                "uf",
                "site",
                "email",
                "telefone_ligacao",
                "contato_fonte_cnpjs",
                "contato_dataset_store",
                "contato_coletado_em",
            ],
        )
        writer.writeheader()
        writer.writerow(
            {
                "cnpj": "12345678000190",
                "empresa": "Example Industrial",
                "cidade": "Florianópolis",
                "uf": "SC",
                "site": "https://example.com",
                "email": "sales@example.com",
                "telefone_ligacao": "'+5548999999999",
                "contato_fonte_cnpjs": "12345678000190",
                "contato_dataset_store": "prospecto-2026-11.duckdb",
                "contato_coletado_em": "2026-11-18T10:00:00+00:00",
            }
        )
    from app.application.prospecting.field_verification import FieldVerificationService

    store = SQLiteOSINTEvidenceStore(tmp_path / "snapshot.sqlite3")
    service = FieldVerificationService(store)
    assert service.import_receita_contacts_csv(str(source)) == 5
    report = service.build_report(["12345678000190"], now=NOW)
    phone = report["companies"][0]["fields"]["phone"]
    assert phone["status"] == "single_source"
    assert phone["candidates"][0]["sources"] == ["receita_federal_cnpj_open_data"]
    assert phone["candidates"][0]["freshness_bases"] == ["dataset_reference_month"]
    store.close()


def test_website_observer_extracts_public_contact_details_and_respects_robots(tmp_path):
    from app.application.prospecting.field_verification import WebsiteContactObserver

    class Response:
        def __init__(self, status_code, text=""):
            self.status_code, self.text = status_code, text

    class HTTP:
        def get(self, url, **kwargs):
            if url.endswith("/robots.txt"):
                return Response(404)
            if url.endswith("/contato"):
                return Response(
                    200,
                    "<main>Telefone: (48) 99999-9999 e-mail: vendas@example.com</main>",
                )
            return Response(
                200,
                "<html><body>Example Industrial 12345678000190 "
                '<a href="/contato">Contato</a></body></html>',
            )

    class DNS:
        def resolve(self, domain):
            return ["93.184.216.34"]

    store = SQLiteOSINTEvidenceStore(tmp_path / "website.sqlite3")
    observer = WebsiteContactObserver(
        http_client=HTTP(),
        dns_resolver=DNS(),
        store=store,
        request_interval_seconds=0,
    )
    result = observer.observe_company(
        {
            "cnpj": "12345678000190",
            "empresa": "Example Industrial",
            "site": "",
            "email": "vendas@example.com",
        },
        now=NOW,
    )

    assert result["identity_status"] == "cnpj_match"
    assert result["emails_found"] == 1
    assert result["phones_found"] == 1
    records = store.list_field_observations("12345678000190")
    assert {item["field_name"] for item in records} == {"email", "phone", "website"}
    assert all(item["source_family"] == "company_published" for item in records)
    assert all(item["metadata"]["reachability_tested"] is False for item in records)
    contact_records = [
        item for item in records if item["field_name"] in {"phone", "email"}
    ]
    assert all(item["source_url"].endswith("/contato") for item in contact_records)
    assert all(
        item["metadata"]["freshness_basis"] == "unknown" for item in contact_records
    )
    assert (
        assess_field_observations("phone", records, now=NOW)["status"] == "age_unknown"
    )
    assert (
        assess_field_observations("email", records, now=NOW)["status"] == "age_unknown"
    )
    store.close()


def test_source_rate_limit_survives_cli_restarts(tmp_path):
    from datetime import datetime

    store = SQLiteOSINTEvidenceStore(tmp_path / "source-requests.sqlite3")
    store.record_source_request(
        "cnpjws_public_api",
        "12345678000190",
        status="429",
        requested_at=datetime.now(UTC).isoformat(),
        cooldown_seconds=60,
    )
    assert (
        store.source_request_wait_seconds("cnpjws_public_api", min_interval_seconds=21)
        >= 59
    )
    store.close()


def test_two_phones_from_one_registry_snapshot_are_not_mislabelled_as_source_conflict():
    result = assess_field_observations(
        "phone",
        [
            observation(),
            observation(value="+554830353639"),
        ],
        now=NOW,
    )
    assert result["status"] == "multiple_values_same_source"
    assert result["recommended_value"] is None


def test_registry_mirror_disagreement_is_not_independent_source_conflict():
    result = assess_field_observations(
        "city",
        [
            observation(value="São José", field_name="city"),
            observation(
                value="Florianópolis",
                source_id="cnpjws_public_api",
                source_family="public_registry",
                source_updated_at=NOW - timedelta(days=2),
                field_name="city",
            ),
        ],
        now=NOW,
    )
    assert result["status"] == "same_family_conflict"
    assert result["independent_source_families"] == 1


def test_unverified_email_domain_is_kept_as_candidate_not_as_corroboration():
    result = assess_field_observations(
        "phone",
        [
            observation(),
            observation(
                value="+5548998887777",
                source_id="company_website",
                source_family="unverified_domain",
                metadata={
                    "freshness_basis": "observation_time",
                    "identity_status": "unverified",
                },
            ),
        ],
        now=NOW,
    )
    assert result["status"] == "single_source"
    assert result["recommended_value"] == "+5548999999999"
    assert result["unverified_observation_count"] == 1
    assert result["candidate_count"] == 2


def test_multiple_phone_numbers_reported_by_both_registry_sources_are_not_conflict():
    result = assess_field_observations(
        "phone",
        [
            observation(value="+554830353639"),
            observation(value="+554832413600"),
            observation(
                value="+554830353639",
                source_id="cnpjws_public_api",
                source_family="public_registry",
                source_updated_at=NOW - timedelta(days=2),
            ),
            observation(
                value="+554832413600",
                source_id="cnpjws_public_api",
                source_family="public_registry",
                source_updated_at=NOW - timedelta(days=2),
            ),
        ],
        now=NOW,
    )
    assert result["status"] == "multiple_values_same_family"
    assert result["recommended_values"] == ["+554830353639", "+554832413600"]


def test_city_normalization_ignores_accents_for_comparison():
    assert normalize_field_value("city", "Florianópolis") == normalize_field_value(
        "city", "Florianopolis"
    )


def test_assessment_recanonicalizes_older_stored_text_observations():
    records = [
        {
            **observation(value="Florianópolis"),
            "field_name": "city",
            "normalized_value": "florianópolis",
        },
        {
            **observation(
                value="Florianopolis",
                source_id="cnpjws_public_api",
                source_family="public_registry",
                source_updated_at=NOW - timedelta(days=2),
            ),
            "field_name": "city",
            "normalized_value": "florianopolis",
        },
    ]
    result = assess_field_observations("city", records, now=NOW)
    assert result["status"] == "same_family_multiple_observations"
    assert result["candidate_count"] == 1


def test_company_phone_list_and_establishment_scopes_are_kept_separate(tmp_path):
    store = SQLiteOSINTEvidenceStore(tmp_path / "branches.sqlite3")
    for branch, phone in (
        ("12345678000190", "+554830353639"),
        ("12345678000270", "+554832413600"),
    ):
        store.add_field_observation(
            company_id="12345678000190",
            establishment_id=branch,
            field_name="phone",
            normalized_value=normalize_field_value("phone", phone),
            source_value=phone,
            source_id="receita_federal_cnpj_open_data",
            source_name="Receita Federal",
            source_family="public_registry",
            source_url="https://www.gov.br/receitafederal",
            source_updated_at=None,
            observed_at=NOW.isoformat(),
            confidence=0.9,
            verification_method="monthly_snapshot",
            metadata={"freshness_basis": "observation_time"},
        )
    from app.application.prospecting.field_verification import FieldVerificationService

    report = FieldVerificationService(store).build_report(["12345678000190"], now=NOW)
    assert report["source_ids_present"] == ["receita_federal_cnpj_open_data"]
    assert report["source_families_present"] == ["public_registry"]
    company_phone = report["companies"][0]["fields"]["phone"]
    assert company_phone["status"] == "multiple_values_across_establishments"
    branch_phone = report["companies"][0]["establishments"]
    assert branch_phone["12345678000190"]["phone"]["status"] == "single_source"
    assert branch_phone["12345678000270"]["phone"]["status"] == "single_source"
    store.close()


def test_receita_import_uses_per_value_establishment_provenance(tmp_path):
    import csv
    import json

    from app.application.prospecting.field_verification import FieldVerificationService

    source = tmp_path / "contacts-with-origins.csv"
    with source.open("w", encoding="utf-8", newline="") as handle:
        writer = csv.DictWriter(
            handle,
            fieldnames=[
                "cnpj",
                "empresa",
                "cidade",
                "uf",
                "email",
                "telefone_ligacao",
                "telefone_whatsapp",
                "contato_fonte_cnpjs",
                "contato_telefone_origens",
                "contato_email_origens",
                "contato_dataset_store",
                "contato_coletado_em",
            ],
        )
        writer.writeheader()
        writer.writerow(
            {
                "cnpj": "12345678000190",
                "empresa": "Example",
                "cidade": "Florianópolis",
                "uf": "SC",
                "email": "sales@example.com",
                "telefone_ligacao": "'+554830353639;+554832413600",
                "telefone_whatsapp": "'+554830353639;+554832413600",
                "contato_fonte_cnpjs": "12345678000190;12345678000270",
                "contato_telefone_origens": json.dumps(
                    {
                        "+554830353639": ["12345678000190"],
                        "+554832413600": ["12345678000270"],
                    }
                ),
                "contato_email_origens": json.dumps(
                    {
                        "sales@example.com": ["12345678000190"],
                    }
                ),
                "contato_dataset_store": "prospecto-2026-11.duckdb",
                "contato_coletado_em": NOW.isoformat(),
            }
        )
    store = SQLiteOSINTEvidenceStore(tmp_path / "origins.sqlite3")
    service = FieldVerificationService(store)
    service.import_receita_contacts_csv(str(source))
    records = store.list_field_observations("12345678000190", "phone")
    assert {item["establishment_id"] for item in records} == {
        "12345678000190",
        "12345678000270",
    }
    store.close()


def test_name_match_without_cnpj_is_still_only_a_candidate():
    result = assess_field_observations(
        "website",
        [
            {
                "field_name": "website",
                "normalized_value": "lopesvidros.com",
                "source_id": "company_website",
                "source_family": "unverified_domain",
                "observed_at": NOW.isoformat(),
                "source_updated_at": None,
                "confidence": 0.70,
                "metadata": {
                    "identity_status": "name_match",
                    "freshness_basis": "observation_time",
                },
            }
        ],
        now=NOW,
    )
    assert result["status"] == "unverified_candidate"
    assert result["recommended_value"] is None


def test_successful_source_request_is_cached_even_when_values_did_not_change(tmp_path):
    store = SQLiteOSINTEvidenceStore(tmp_path / "source-cache.sqlite3")
    store.record_source_request(
        "cnpjws_public_api",
        "12345678000190",
        status="200",
        requested_at=datetime.now(UTC).isoformat(),
    )
    assert store.has_recent_source_request(
        "12345678000190", "cnpjws_public_api", within_days=30
    )
    store.close()


def test_receita_snapshot_import_supports_resumable_csv_offsets(tmp_path):
    import csv

    from app.application.prospecting.field_verification import FieldVerificationService

    source = tmp_path / "batch.csv"
    fields = [
        "cnpj",
        "empresa",
        "cidade",
        "uf",
        "email",
        "telefone_ligacao",
        "contato_dataset_store",
        "contato_coletado_em",
    ]
    with source.open("w", encoding="utf-8", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=fields)
        writer.writeheader()
        for cnpj, name in (
            ("12345678000190", "Empresa Um"),
            ("12345678000270", "Empresa Dois"),
        ):
            writer.writerow(
                {
                    "cnpj": cnpj,
                    "empresa": name,
                    "cidade": "São José",
                    "uf": "SC",
                    "email": "",
                    "telefone_ligacao": "",
                    "contato_dataset_store": "prospecto-2026-11.duckdb",
                    "contato_coletado_em": NOW.isoformat(),
                }
            )
    store = SQLiteOSINTEvidenceStore(tmp_path / "batch.sqlite3")
    service = FieldVerificationService(store)
    assert service.import_receita_contacts_csv(str(source), limit=1, offset=1) == 3
    assert store.list_field_observations("12345678000190") == []
    assert len(store.list_field_observations("12345678000270")) == 3
    store.close()
