"""Passive company-domain OSINT with append-only, provenance-rich evidence."""

from __future__ import annotations

import csv
import hashlib
import ipaddress
import json
import re
import time
import unicodedata
from collections.abc import Iterable, Mapping
from datetime import UTC, datetime
from pathlib import Path
from typing import Any, Protocol
from urllib.parse import quote, urlparse

PUBLIC_MAIL_PROVIDERS = frozenset(
    {
        "gmail.com",
        "gmail.com.br",
        "googlemail.com",
        "hotmail.com",
        "hotmail.com.br",
        "outlook.com",
        "outlook.com.br",
        "live.com",
        "live.com.br",
        "msn.com",
        "yahoo.com",
        "yahoo.com.br",
        "icloud.com",
        "me.com",
        "mac.com",
        "aol.com",
        "proton.me",
        "protonmail.com",
        "gmx.com",
        "zoho.com",
        "uol.com.br",
        "bol.com.br",
        "terra.com.br",
        "ig.com.br",
        "yandex.com",
        "mail.com",
    }
)


def _clean(value: Any) -> str:
    return str(value or "").strip().lstrip("'").strip()


def _normalize_domain(value: str) -> str | None:
    raw = _clean(value)
    if not raw:
        return None
    parsed = urlparse(raw if "://" in raw else f"https://{raw}")
    host = (parsed.hostname or "").rstrip(".").lower()
    if host.startswith("www."):
        host = host[4:]
    if not host or len(host) > 253 or "." not in host:
        return None
    try:
        host = host.encode("idna").decode("ascii")
        ipaddress.ip_address(host)
    except ValueError:
        pass
    else:
        return None
    if not re.fullmatch(
        r"(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}", host
    ):
        return None
    return host


def extract_company_domains(
    rows: Iterable[Mapping[str, Any]],
) -> dict[str, tuple[str, ...]]:
    """Extract declared site and non-public email domains; never guess domains."""
    result = {}
    for row in rows:
        cnpj = re.sub(r"\D", "", _clean(row.get("cnpj")))
        if len(cnpj) != 14:
            continue
        domains = []
        site = _normalize_domain(_clean(row.get("site")))
        if site:
            domains.append(site)
        email = _clean(row.get("email"))
        if "@" in email:
            mail_domain = _normalize_domain(email.rsplit("@", 1)[1])
            if mail_domain and mail_domain not in PUBLIC_MAIL_PROVIDERS:
                domains.append(mail_domain)
        result[cnpj] = tuple(dict.fromkeys(domains))
    return result


def _public_addresses(addresses: Iterable[str]) -> tuple[str, ...]:
    values = set()
    for value in addresses:
        try:
            parsed = ipaddress.ip_address(value)
        except ValueError:
            continue
        if parsed.is_global:
            values.add(str(parsed))
    return tuple(sorted(values))


class DNSResolver(Protocol):
    def resolve(self, domain: str) -> list[str]: ...


class OSINTEvidenceStore(Protocol):
    def add(
        self,
        *,
        company_id: str,
        domain: str,
        source_type: str,
        source_url: str,
        evidence: Mapping[str, Any],
        confidence: float,
        observed_at: str | None = None,
    ) -> bool: ...
    def count_for_company(self, company_id: str) -> int: ...


class CompanyOSINTEnricher:
    """Collect passive DNS, RDAP and website evidence for declared company domains."""

    USER_AGENT = "Jarvis-Prospecto-OSINT/1.0 (+passive public-record research)"

    def __init__(
        self,
        *,
        http_client: Any,
        dns_resolver: DNSResolver,
        store: OSINTEvidenceStore,
        request_interval_seconds: float = 0.25,
    ) -> None:
        self.http = http_client
        self.dns = dns_resolver
        self.store = store
        if request_interval_seconds < 0:
            raise ValueError("request_interval_seconds cannot be negative")
        self.request_interval_seconds = request_interval_seconds
        self._last_request = 0.0

    def _get(self, url: str, **kwargs: Any) -> Any:
        elapsed = time.monotonic() - self._last_request
        if elapsed < self.request_interval_seconds:
            time.sleep(self.request_interval_seconds - elapsed)
        response = self.http.get(url, **kwargs)
        self._last_request = time.monotonic()
        return response

    def _record(
        self,
        *,
        company_id: str,
        domain: str,
        source_type: str,
        url: str,
        evidence: Mapping[str, Any],
        confidence: float,
    ) -> bool:
        return self.store.add(
            company_id=company_id,
            domain=domain,
            source_type=source_type,
            source_url=url,
            evidence=evidence,
            confidence=confidence,
        )

    def enrich_company(self, company: Mapping[str, Any]) -> dict[str, Any]:
        company_id = re.sub(r"\D", "", _clean(company.get("cnpj")))
        if len(company_id) != 14:
            return {
                "success": False,
                "error": "invalid_cnpj",
                "inserted": 0,
                "evidence_count": 0,
            }
        domains = extract_company_domains([company]).get(company_id, ())
        site_domain = _normalize_domain(_clean(company.get("site")))
        inserted = 0
        errors: list[dict[str, str]] = []
        for domain in domains:
            domain_url = f"https://{domain}/"
            discovery_method = (
                "declared_website"
                if domain == site_domain
                else "corporate_email_domain"
            )
            association_confidence = (
                0.65 if discovery_method == "declared_website" else 0.40
            )
            inserted += self._record(
                company_id=company_id,
                domain=domain,
                source_type="domain_candidate",
                url=domain_url,
                evidence={
                    "domain": domain,
                    "discovery_method": discovery_method,
                    "identity_status": "candidate_not_proven",
                },
                confidence=association_confidence,
            )
            try:
                addresses = _public_addresses(self.dns.resolve(domain))
            except Exception as exc:
                addresses = ()
                errors.append({"source": "dns", "error": type(exc).__name__})
            if addresses:
                inserted += self._record(
                    company_id=company_id,
                    domain=domain,
                    source_type="dns_record",
                    url=f"dns://system-resolver/{domain}",
                    evidence={
                        "resolver": "system",
                        "a_aaaa": list(addresses),
                        "public_addresses_only": True,
                    },
                    confidence=association_confidence,
                )
            else:
                continue
            try:
                response = self._get(domain_url, timeout=8.0, follow_redirects=False)
                status = int(response.status_code)
                if status < 400 and status not in (301, 302, 303, 307, 308):
                    body = str(response.text or "")[:1_000_000]
                    title_match = re.search(
                        r"<title[^>]*>(.*?)</title>", body, re.I | re.S
                    )
                    title = (
                        re.sub(r"\s+", " ", title_match.group(1)).strip()[:200]
                        if title_match
                        else ""
                    )
                    cnpj_match = company_id in re.sub(r"\D", "", body)
                    company_name = _clean(company.get("empresa"))
                    normalized_body = (
                        unicodedata.normalize("NFKD", body)
                        .encode("ascii", "ignore")
                        .decode()
                        .lower()
                    )
                    normalized_name = (
                        unicodedata.normalize("NFKD", company_name)
                        .encode("ascii", "ignore")
                        .decode()
                        .lower()
                    )
                    tokens = re.findall(r"[a-z0-9]{4,}", normalized_name)
                    matched_tokens = sorted(
                        {token for token in tokens if token in normalized_body}
                    )
                    identity = (
                        "cnpj_match"
                        if cnpj_match
                        else "name_match"
                        if len(matched_tokens) >= 2
                        else "unverified"
                    )
                    confidence = (
                        0.98
                        if cnpj_match
                        else 0.82
                        if identity == "name_match"
                        else association_confidence
                    )
                    inserted += self._record(
                        company_id=company_id,
                        domain=domain,
                        source_type="website_observation",
                        url=domain_url,
                        evidence={
                            "http_status": status,
                            "title": title,
                            "identity_status": identity,
                            "matched_name_tokens": matched_tokens,
                        },
                        confidence=confidence,
                    )
            except Exception as exc:
                errors.append({"source": "website", "error": type(exc).__name__})
            try:
                rdap_url = f"https://rdap.org/domain/{quote(domain, safe='.-')}"
                response = self._get(rdap_url, timeout=8.0, follow_redirects=True)
                if response.status_code < 400:
                    payload = response.json()
                    # Exclude RDAP entity/vCard fields, which may contain personal data.
                    safe_payload = {
                        "ldh_name": payload.get("ldhName"),
                        "status": payload.get("status", [])[:20],
                        "nameservers": sorted(
                            {
                                str(item.get("ldhName", "")).lower()
                                for item in payload.get("nameservers", [])
                                if item.get("ldhName")
                            }
                        )[:20],
                        "events": [
                            {
                                "event_action": item.get("eventAction"),
                                "event_date": item.get("eventDate"),
                            }
                            for item in payload.get("events", [])[:20]
                            if item.get("eventAction") and item.get("eventDate")
                        ],
                    }
                    inserted += self._record(
                        company_id=company_id,
                        domain=domain,
                        source_type="rdap_record",
                        url=rdap_url,
                        evidence=safe_payload,
                        confidence=association_confidence,
                    )
            except Exception as exc:
                errors.append({"source": "rdap", "error": type(exc).__name__})
        return {
            "success": True,
            "company_id": company_id,
            "domains_checked": len(domains),
            "inserted": inserted,
            "evidence_count": self.store.count_for_company(company_id),
            "errors": errors,
        }

    def enrich_csv(
        self, source: str | Path, report_path: str | Path, *, limit: int | None = None
    ) -> dict[str, Any]:
        source_path, output_path = Path(source), Path(report_path)
        if output_path.exists():
            raise FileExistsError(f"output already exists: {output_path}")
        with source_path.open("r", encoding="utf-8-sig", newline="") as handle:
            rows = list(csv.DictReader(handle))
        selected = rows[:limit] if limit is not None else rows
        results = [self.enrich_company(row) for row in selected]
        report = {
            "generated_at": datetime.now(UTC).isoformat(),
            "source_file": source_path.name,
            "source_sha256": hashlib.sha256(source_path.read_bytes()).hexdigest(),
            "companies_in_source": len(rows),
            "companies_processed": len(results),
            "companies_with_domains": sum(
                item.get("domains_checked", 0) > 0 for item in results
            ),
            "evidence_inserted": sum(item.get("inserted", 0) for item in results),
            "companies": results,
            "outbound_contact_performed": False,
        }
        output_path.parent.mkdir(parents=True, exist_ok=True)
        with output_path.open("x", encoding="utf-8") as handle:
            json.dump(report, handle, ensure_ascii=False, indent=2)
            handle.write("\n")
        return report
