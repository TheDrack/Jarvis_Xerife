import csv
import json

from app.adapters.infrastructure.prospecting.osint_evidence_store import (
    SQLiteOSINTEvidenceStore,
)
from app.application.prospecting.osint_enrichment import (
    CompanyOSINTEnricher,
    extract_company_domains,
)


class FakeResponse:
    def __init__(self, status_code=200, payload=None, text=""):
        self.status_code = status_code
        self._payload = payload or {}
        self.text = text
        self.url = "https://example.com/"

    def raise_for_status(self):
        if self.status_code >= 400:
            raise RuntimeError(f"HTTP {self.status_code}")

    def json(self):
        return self._payload


class FakeHTTP:
    def __init__(self):
        self.calls = []

    def get(self, url, **kwargs):
        self.calls.append(url)
        if "rdap.org" in url:
            return FakeResponse(
                payload={
                    "ldhName": "example.com",
                    "status": ["active"],
                    "nameservers": [{"ldhName": "ns1.example.com"}],
                }
            )
        return FakeResponse(
            text="<html><title>Example Industrial</title><body>Example Industrial Ltda</body></html>"
        )


class FakeDNS:
    def resolve(self, domain):
        return ["93.184.216.34"]


def test_extract_company_domains_ignores_public_mail_providers_and_spreadsheet_prefix():
    rows = [
        {
            "cnpj": "12345678000190",
            "empresa": "Alpha",
            "site": "",
            "email": "'contato@gmail.com",
        },
        {
            "cnpj": "12345678000191",
            "empresa": "Beta",
            "site": "",
            "email": "vendas@beta-industria.com.br",
        },
        {
            "cnpj": "12345678000192",
            "empresa": "Gamma",
            "site": "https://gamma.com.br",
            "email": "",
        },
    ]

    domains = extract_company_domains(rows)

    assert domains["12345678000190"] == ()
    assert domains["12345678000191"] == ("beta-industria.com.br",)
    assert domains["12345678000192"] == ("gamma.com.br",)


def test_enrichment_persists_provenance_and_is_idempotent(tmp_path):
    store = SQLiteOSINTEvidenceStore(tmp_path / "evidence.sqlite3")
    enricher = CompanyOSINTEnricher(
        http_client=FakeHTTP(),
        dns_resolver=FakeDNS(),
        store=store,
        request_interval_seconds=0,
    )
    company = {
        "cnpj": "12345678000190",
        "empresa": "Example Industrial Ltda",
        "site": "https://example.com",
        "email": "sales@example.com",
    }

    first = enricher.enrich_company(company)
    second = enricher.enrich_company(company)

    assert first["success"] is True
    assert first["evidence_count"] >= 3
    assert second["inserted"] == 0
    records = store.list_for_company("12345678000190")
    assert len(records) == first["evidence_count"]
    assert {item["source_type"] for item in records} >= {
        "domain_candidate",
        "dns_record",
        "rdap_record",
    }
    assert all(item["source_url"] for item in records)
    assert all(item["content_hash"] for item in records)
    store.close()


def test_private_dns_answers_are_not_fetched_or_persisted_as_public_infrastructure(
    tmp_path,
):
    class PrivateDNS:
        def resolve(self, domain):
            return ["127.0.0.1"]

    http = FakeHTTP()
    store = SQLiteOSINTEvidenceStore(tmp_path / "private.sqlite3")
    enricher = CompanyOSINTEnricher(
        http_client=http,
        dns_resolver=PrivateDNS(),
        store=store,
        request_interval_seconds=0,
    )

    result = enricher.enrich_company(
        {
            "cnpj": "12345678000190",
            "empresa": "Example",
            "site": "https://example.com",
            "email": "",
        }
    )

    assert result["success"] is True
    assert not any(
        "example.com/" in url and "rdap.org" not in url for url in http.calls
    )
    assert not any(
        item["source_type"] == "dns_record"
        for item in store.list_for_company("12345678000190")
    )
    store.close()


def test_csv_runner_writes_summary_without_modifying_input(tmp_path):
    source = tmp_path / "contacts.csv"
    output = tmp_path / "summary.json"
    with source.open("w", encoding="utf-8", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=["cnpj", "empresa", "site", "email"])
        writer.writeheader()
        writer.writerow(
            {
                "cnpj": "12345678000190",
                "empresa": "Example",
                "site": "https://example.com",
                "email": "sales@example.com",
            }
        )
    original = source.read_bytes()
    store = SQLiteOSINTEvidenceStore(tmp_path / "evidence.sqlite3")
    enricher = CompanyOSINTEnricher(
        http_client=FakeHTTP(),
        dns_resolver=FakeDNS(),
        store=store,
        request_interval_seconds=0,
    )

    report = enricher.enrich_csv(source, output, limit=1)

    assert report["companies_processed"] == 1
    assert json.loads(output.read_text(encoding="utf-8"))["companies_processed"] == 1
    assert source.read_bytes() == original
    store.close()


def test_evidence_export_is_formula_safe_and_never_overwrites(tmp_path):
    store = SQLiteOSINTEvidenceStore(tmp_path / "evidence.sqlite3")
    store.add(
        company_id="12345678000190",
        domain="=1+1",
        source_type="website_observation",
        source_url="=1+1",
        evidence={"title": "=1+1"},
        confidence=0.8,
    )
    output = tmp_path / "evidence.csv"
    store.export_csv(output, ["12345678000190"])
    text = output.read_text(encoding="utf-8")
    assert "'=" in text
    import pytest

    with pytest.raises(FileExistsError):
        store.export_csv(output, ["12345678000190"])
    store.close()


def test_invalid_cnpj_is_rejected_without_network_calls(tmp_path):
    class NeverDNS:
        def resolve(self, domain):
            raise AssertionError("DNS must not run for an invalid CNPJ")

    store = SQLiteOSINTEvidenceStore(tmp_path / "invalid.sqlite3")
    enricher = CompanyOSINTEnricher(
        http_client=FakeHTTP(),
        dns_resolver=NeverDNS(),
        store=store,
        request_interval_seconds=0,
    )
    result = enricher.enrich_company(
        {
            "cnpj": "123",
            "empresa": "Invalid",
            "site": "https://example.com",
        }
    )
    assert result["success"] is False
    assert result["error"] == "invalid_cnpj"
    assert store.count_for_company("123") == 0
    store.close()
