"""Field-level source verification. Conflicts are preserved; source values are never overwritten."""

from __future__ import annotations

import csv
import json
import re
import time
import unicodedata
from collections import defaultdict
from collections.abc import Mapping
from datetime import UTC, datetime, timedelta
from email.utils import parsedate_to_datetime
from html.parser import HTMLParser
from typing import Any
from urllib.parse import urljoin, urlparse
from urllib.robotparser import RobotFileParser

from app.application.prospecting.osint_enrichment import PUBLIC_MAIL_PROVIDERS

MULTI_VALUE_FIELDS = frozenset({"phone", "email"})

FIELD_MAX_AGE_DAYS = {
    "phone": 60,
    "email": 60,
    "website": 90,
    "address": 180,
    "postal_code": 180,
    "city": 180,
    "state": 365,
    "legal_name": 365,
    "company_name": 365,
    "trade_name": 180,
    "registration_status": 30,
    "primary_cnae": 365,
}


def _digits(value: Any) -> str:
    return re.sub(r"\D", "", str(value or ""))


def _parse_datetime(value: Any) -> datetime | None:
    if not value:
        return None
    try:
        parsed = datetime.fromisoformat(str(value).replace("Z", "+00:00"))
    except (TypeError, ValueError):
        return None
    return (
        parsed.replace(tzinfo=UTC) if parsed.tzinfo is None else parsed.astimezone(UTC)
    )


def _normalise_phone(value: Any) -> str | None:
    digits = _digits(value)
    if digits.startswith("00"):
        digits = digits[2:]
    national = (
        digits[2:] if digits.startswith("55") and len(digits) in (12, 13) else digits
    )
    if len(national) not in (10, 11):
        return None
    ddd, local = national[:2], national[2:]
    if ddd[0] == "0" or len(local) not in (8, 9) or local[0] == "0":
        return None
    return f"+55{ddd}{local}"


def normalize_field_value(field_name: str, value: Any) -> str | None:
    raw = str(value or "").strip().lstrip("'").strip()
    if not raw:
        return None
    if field_name == "phone":
        return _normalise_phone(raw)
    if field_name == "email":
        candidate = raw.casefold()
        return (
            candidate if re.fullmatch(r"[^\s@]+@[^\s@]+\.[^\s@]+", candidate) else None
        )
    if field_name == "postal_code":
        digits = _digits(raw)
        return digits if len(digits) == 8 else None
    if field_name == "website":
        parsed = urlparse(raw if "://" in raw else f"https://{raw}")
        host = (parsed.hostname or "").lower().rstrip(".")
        if not host or "." not in host:
            return None
        return host.removeprefix("www.")
    normalized = unicodedata.normalize("NFKD", unicodedata.normalize("NFKC", raw))
    normalized = "".join(char for char in normalized if not unicodedata.combining(char))
    return re.sub(r"\s+", " ", normalized).strip().casefold()


def _freshness_time(record: Mapping[str, Any]) -> tuple[datetime | None, str]:
    updated = _parse_datetime(record.get("source_updated_at"))
    if updated:
        return updated, "source_updated_at"
    metadata = record.get("metadata") or {}
    month = metadata.get("dataset_reference_month")
    if month and re.fullmatch(r"\d{4}-\d{2}", str(month)):
        try:
            return datetime.strptime(str(month), "%Y-%m").replace(
                tzinfo=UTC
            ), "dataset_reference_month"
        except ValueError:
            pass
    observed = _parse_datetime(record.get("observed_at"))
    if observed and metadata.get("freshness_basis") == "observation_time":
        return observed, "observation_time"
    return None, "unknown"


def assess_field_observations(
    field_name: str,
    observations: list[Mapping[str, Any]],
    *,
    now: datetime | None = None,
) -> dict[str, Any]:
    """Assess one attribute. A single fresh value is only a candidate, never an overwrite."""
    if field_name not in FIELD_MAX_AGE_DAYS:
        raise ValueError(f"unsupported field: {field_name}")
    reference = (now or datetime.now(UTC)).astimezone(UTC)
    max_age = timedelta(days=FIELD_MAX_AGE_DAYS[field_name])
    candidates: dict[str, dict[str, Any]] = {}
    stale_count = unknown_count = unverified_count = 0
    for record in observations:
        if record.get("field_name") != field_name:
            continue
        raw_value = record.get("normalized_value")
        value = normalize_field_value(field_name, raw_value) or str(raw_value or "")
        if not value:
            continue
        freshness, basis = _freshness_time(record)
        age = reference - freshness if freshness else None
        metadata = record.get("metadata") or {}
        identity_unverified = (
            metadata.get("identity_status") in {"unverified", "name_match"}
            or record.get("source_family") == "unverified_domain"
        )
        age_fresh = age is not None and timedelta(0) <= age <= max_age
        fresh = age_fresh and not identity_unverified
        stale_count += int(age is not None and not age_fresh)
        unknown_count += int(age is None)
        unverified_count += int(identity_unverified)
        item = candidates.setdefault(
            value,
            {
                "value": value,
                "establishment_ids": set(),
                "sources": set(),
                "source_families": set(),
                "fresh_sources": set(),
                "fresh_source_families": set(),
                "observations": 0,
                "fresh_observations": 0,
                "unverified_observations": 0,
                "latest_observed_at": None,
                "latest_source_updated_at": None,
                "freshness_bases": set(),
                "source_details": [],
                "confidence": 0.0,
            },
        )
        source = str(record.get("source_id") or "unknown")
        family = str(record.get("source_family") or "unknown")
        establishment_id = _digits(record.get("establishment_id"))
        if len(establishment_id) == 14:
            item["establishment_ids"].add(establishment_id)
        item["sources"].add(source)
        item["source_families"].add(family)
        item["observations"] += 1
        item["fresh_observations"] += int(fresh)
        item["unverified_observations"] += int(identity_unverified)
        item["freshness_bases"].add(basis)
        item["confidence"] = max(
            item["confidence"], float(record.get("confidence") or 0)
        )
        source_detail = {
            "source_id": source,
            "source_name": record.get("source_name"),
            "source_family": family,
            "source_url": record.get("source_url"),
            "source_value": record.get("source_value"),
            "source_updated_at": record.get("source_updated_at"),
            "observed_at": record.get("observed_at"),
            "verification_method": record.get("verification_method"),
            "establishment_id": record.get("establishment_id"),
            "confidence": float(record.get("confidence") or 0),
            "metadata": metadata,
        }
        if source_detail not in item["source_details"]:
            item["source_details"].append(source_detail)
        if fresh:
            item["fresh_sources"].add(source)
            item["fresh_source_families"].add(family)
        observed = _parse_datetime(record.get("observed_at"))
        updated = _parse_datetime(record.get("source_updated_at"))
        if observed and (
            item["latest_observed_at"] is None or observed > item["latest_observed_at"]
        ):
            item["latest_observed_at"] = observed
        if updated and (
            item["latest_source_updated_at"] is None
            or updated > item["latest_source_updated_at"]
        ):
            item["latest_source_updated_at"] = updated

    fresh_candidates = {
        key: item for key, item in candidates.items() if item["fresh_observations"]
    }
    recommended_values = None
    if len(fresh_candidates) > 1:
        source_ids = set().union(
            *(item["fresh_sources"] for item in fresh_candidates.values())
        )
        source_families = set().union(
            *(item["fresh_source_families"] for item in fresh_candidates.values())
        )
        source_sets = {
            tuple(sorted(item["fresh_sources"])) for item in fresh_candidates.values()
        }
        establishment_sets = [
            item["establishment_ids"] for item in fresh_candidates.values()
        ]
        disjoint_establishments = all(establishment_sets) and all(
            not (left & right)
            for index, left in enumerate(establishment_sets)
            for right in establishment_sets[index + 1 :]
        )
        if field_name in MULTI_VALUE_FIELDS:
            if disjoint_establishments:
                status = "multiple_values_across_establishments"
            elif len(source_ids) == 1:
                status = "multiple_values_same_source"
            elif len(source_families) == 1:
                status = "multiple_values_same_family"
            else:
                status = "multiple_contact_values"
            recommended = None
            recommended_values = sorted(fresh_candidates)
        else:
            if len(source_ids) == 1:
                status = "multiple_values_same_source"
            elif len(source_families) == 1 and len(source_sets) == 1:
                status = "multiple_values_same_family"
            elif len(source_families) == 1:
                status = "same_family_conflict"
            elif len(source_sets) == 1:
                status = "multiple_values_corroborated_set"
            else:
                status = "conflict"
            recommended = None
            if status.startswith("multiple_values_"):
                recommended_values = sorted(fresh_candidates)
    elif not fresh_candidates:
        status = (
            "unverified_candidate"
            if unverified_count
            else "stale"
            if candidates and stale_count
            else "age_unknown"
            if candidates
            else "no_data"
        )
        recommended = None
    else:
        candidate = next(iter(fresh_candidates.values()))
        if len(candidate["fresh_source_families"]) >= 2:
            status = "corroborated"
        elif candidate["fresh_observations"] > 1:
            status = "same_family_multiple_observations"
        else:
            status = "single_source"
        recommended = candidate["value"]

    serialised = []
    for item in sorted(candidates.values(), key=lambda value: value["value"]):
        serialised.append(
            {
                **item,
                "establishment_ids": sorted(item["establishment_ids"]),
                "sources": sorted(item["sources"]),
                "source_families": sorted(item["source_families"]),
                "fresh_sources": sorted(item["fresh_sources"]),
                "fresh_source_families": sorted(item["fresh_source_families"]),
                "freshness_bases": sorted(item["freshness_bases"]),
                "source_details": sorted(
                    item["source_details"],
                    key=lambda detail: (
                        str(detail.get("source_id") or ""),
                        str(detail.get("establishment_id") or ""),
                        str(detail.get("source_url") or ""),
                    ),
                ),
                "latest_observed_at": item["latest_observed_at"].isoformat()
                if item["latest_observed_at"]
                else None,
                "latest_source_updated_at": item["latest_source_updated_at"].isoformat()
                if item["latest_source_updated_at"]
                else None,
            }
        )
    return {
        "field_name": field_name,
        "status": status,
        "recommended_value": recommended,
        "recommended_values": recommended_values,
        "automatic_replacement_allowed": False,
        "max_age_days": FIELD_MAX_AGE_DAYS[field_name],
        "independent_source_families": len(
            set().union(
                *(item["fresh_source_families"] for item in fresh_candidates.values())
            )
        )
        if fresh_candidates
        else 0,
        "candidate_count": len(candidates),
        "fresh_candidate_count": len(fresh_candidates),
        "stale_observation_count": stale_count,
        "unknown_age_observation_count": unknown_count,
        "unverified_observation_count": unverified_count,
        "candidates": serialised,
    }


class CnpjWsPublicProvider:
    """Public CNPJ.ws adapter: 3 req/min; never retries 429 immediately."""

    SOURCE_ID = "cnpjws_public_api"
    SOURCE_NAME = "CNPJ.ws - API Pública"
    SOURCE_FAMILY = "public_registry"
    BASE_URL = "https://publica.cnpj.ws/cnpj/"

    def __init__(
        self,
        http_client: Any,
        *,
        min_interval_seconds: float = 21.0,
        sleep=time.sleep,
        monotonic=time.monotonic,
    ) -> None:
        if min_interval_seconds < 20:
            raise ValueError(
                "CNPJ.ws public API requires at least 20 seconds between requests"
            )
        self.http, self.min_interval = http_client, min_interval_seconds
        self.sleep, self.monotonic = sleep, monotonic
        self._last_request: float | None = None
        self._blocked_until = 0.0
        self.last_status_code: int | None = None

    def fetch(self, cnpj: str, *, now: datetime | None = None) -> dict[str, Any]:
        digits = _digits(cnpj)
        if len(digits) != 14:
            raise ValueError("CNPJ.ws lookup requires a 14-digit CNPJ")
        current = self.monotonic()
        due = max(
            self._blocked_until,
            self._last_request + self.min_interval
            if self._last_request is not None
            else current,
        )
        if due > current:
            self.sleep(due - current)
        response = self.http.get(
            f"{self.BASE_URL}{digits}", timeout=12.0, follow_redirects=False
        )
        self._last_request = self.monotonic()
        self.last_status_code = int(response.status_code)
        if response.status_code == 429:
            self._blocked_until = self.monotonic() + 60.0
            return {}
        if response.status_code >= 400:
            return {}
        payload = response.json()
        if not isinstance(payload, dict) or not isinstance(
            payload.get("estabelecimento"), dict
        ):
            return {}
        establishment = payload["estabelecimento"]
        returned = _digits(establishment.get("cnpj"))
        if returned and returned != digits:
            return {}
        updated = _parse_datetime(
            establishment.get("atualizado_em") or payload.get("atualizado_em")
        )
        updated_iso = updated.isoformat() if updated else None
        city, state = establishment.get("cidade"), establishment.get("estado")
        activity = establishment.get("atividade_principal")
        address = " ".join(
            str(value).strip()
            for value in (
                establishment.get("tipo_logradouro"),
                establishment.get("logradouro"),
                establishment.get("numero"),
                establishment.get("complemento"),
                establishment.get("bairro"),
            )
            if value
        )
        values = {
            "legal_name": payload.get("razao_social"),
            "trade_name": establishment.get("nome_fantasia"),
            "phone": _normalise_phone(
                f"{establishment.get('ddd1') or ''}{establishment.get('telefone1') or ''}"
            ),
            "email": establishment.get("email"),
            "address": address,
            "postal_code": establishment.get("cep"),
            "city": city.get("nome") if isinstance(city, dict) else city,
            "state": state.get("sigla") if isinstance(state, dict) else state,
            "registration_status": establishment.get("situacao_cadastral"),
            "primary_cnae": activity.get("id") if isinstance(activity, dict) else None,
            "website": establishment.get("site"),
        }
        return {
            "source_id": self.SOURCE_ID,
            "source_name": self.SOURCE_NAME,
            "source_family": self.SOURCE_FAMILY,
            "source_url": f"{self.BASE_URL}{digits}",
            "source_updated_at": updated_iso,
            "observed_at": (now or datetime.now(UTC)).astimezone(UTC).isoformat(),
            "verification_method": "cnpjws_public_api",
            "metadata": {
                "provider_updated_at": updated_iso,
                "provider_lag_notice_days": 45,
                "freshness_basis": "source_updated_at" if updated_iso else "unknown",
                "independence_note": "registry aggregator sharing public-record lineage with Receita Federal",
            },
            "fields": {
                key: str(value).strip()
                for key, value in values.items()
                if value is not None
                and str(value).strip()
                and normalize_field_value(key, value)
            },
            "additional_phones": [
                value
                for value in (
                    _normalise_phone(
                        f"{establishment.get('ddd2') or ''}{establishment.get('telefone2') or ''}"
                    ),
                )
                if value
            ],
        }


class _WebsiteHTMLParser(HTMLParser):
    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.text: list[str] = []
        self.links: list[str] = []
        self.emails: set[str] = set()
        self.phones: set[str] = set()
        self._jsonld = False
        self._script: list[str] = []
        self.jsonld: list[str] = []

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        values = {key.lower(): value or "" for key, value in attrs}
        href = values.get("href", "")
        if tag.lower() == "a" and href:
            if href.lower().startswith("mailto:"):
                self.emails.add(href[7:].split("?", 1)[0].strip().casefold())
            elif href.lower().startswith("tel:"):
                self.phones.add(href[4:].split("?", 1)[0].strip())
            else:
                self.links.append(href)
        itemprop = values.get("itemprop", "").casefold()
        content = values.get("content") or values.get("value") or ""
        if itemprop == "email" and content:
            self.emails.add(content.strip().casefold())
        if itemprop == "telephone" and content:
            self.phones.add(content.strip())
        if (
            tag.lower() == "script"
            and values.get("type", "").casefold() == "application/ld+json"
        ):
            self._jsonld, self._script = True, []

    def handle_endtag(self, tag: str) -> None:
        if tag.lower() == "script" and self._jsonld:
            self.jsonld.append("".join(self._script))
            self._jsonld, self._script = False, []

    def handle_data(self, data: str) -> None:
        (self._script if self._jsonld else self.text).append(data)


def _jsonld_contacts(values: list[str], emails: set[str], phones: set[str]) -> None:
    for raw in values:
        try:
            stack = [json.loads(raw)]
        except (TypeError, ValueError):
            continue
        while stack:
            item = stack.pop()
            if isinstance(item, list):
                stack.extend(item)
            elif isinstance(item, dict):
                for key, target in (("email", emails), ("telephone", phones)):
                    if isinstance(item.get(key), str):
                        target.add(item[key].removeprefix("mailto:").strip())
                stack.extend(
                    value for value in item.values() if isinstance(value, (dict, list))
                )


def _website_phones(values: set[str], text: str) -> set[str]:
    pattern = re.compile(
        r"(?<!\d)(?:\+?55[\s().-]*)?(?:\(?[1-9]\d\)?[\s.-]*)?(?:9\d{4}|[2-9]\d{3})[\s.-]?\d{4}(?!\d)"
    )
    candidates = set(values) | set(pattern.findall(text))
    return {normal for value in candidates if (normal := _normalise_phone(value))}


class WebsiteContactObserver:
    """Observe same-origin public contact pages, honour robots.txt, never test reachability."""

    USER_AGENT = (
        "Jarvis-Prospecto-OSINT/1.1 (+passive public business contact verification)"
    )

    def __init__(
        self,
        *,
        http_client: Any,
        dns_resolver: Any,
        store: Any,
        request_interval_seconds: float = 1.0,
    ) -> None:
        self.http, self.dns, self.store = http_client, dns_resolver, store
        self.interval, self._last_request = request_interval_seconds, None

    def _get(self, url: str) -> Any:
        if self._last_request is not None:
            elapsed = time.monotonic() - self._last_request
            if elapsed < self.interval:
                time.sleep(self.interval - elapsed)
        response = self.http.get(url, timeout=10.0, follow_redirects=False)
        self._last_request = time.monotonic()
        return response

    def observe_company(
        self, company: Mapping[str, Any], *, now: datetime | None = None
    ) -> dict[str, Any]:
        import ipaddress

        company_id = _digits(company.get("cnpj"))
        site_value = str(company.get("site") or "").strip()
        email_value = str(company.get("email") or "").lstrip("'").strip()
        discovery_method = (
            "declared_website" if site_value else "corporate_email_domain"
        )
        domain_value = site_value
        if not domain_value:
            for email in re.split(r"[;,]", email_value):
                if "@" not in email:
                    continue
                email_domain = email.rsplit("@", 1)[1].strip().casefold()
                if email_domain and email_domain not in PUBLIC_MAIL_PROVIDERS:
                    domain_value = email_domain
                    break
        domain = normalize_field_value("website", domain_value)
        if len(company_id) != 14 or not domain:
            return {
                "success": False,
                "reason": "missing_valid_cnpj_or_domain_candidate",
                "fields_observed": 0,
            }
        try:
            addresses = self.dns.resolve(domain)
            if not any(ipaddress.ip_address(value).is_global for value in addresses):
                return {
                    "success": False,
                    "reason": "no_public_dns_address",
                    "fields_observed": 0,
                }
        except Exception:
            return {
                "success": False,
                "reason": "dns_resolution_failed",
                "fields_observed": 0,
            }
        origin, robots_url = f"https://{domain}", f"https://{domain}/robots.txt"
        try:
            response = self._get(robots_url)
            robots = RobotFileParser()
            robots.set_url(robots_url)
            if response.status_code == 404:
                robots.parse([])
            elif response.status_code < 400:
                robots.parse(str(response.text or "").splitlines())
            else:
                return {
                    "success": False,
                    "reason": "robots_unavailable",
                    "fields_observed": 0,
                }
        except Exception:
            return {
                "success": False,
                "reason": "robots_unavailable",
                "fields_observed": 0,
            }

        pages, visited = [f"{origin}/"], set()
        page_updates: dict[str, str | None] = {}
        email_pages: dict[str, set[str]] = defaultdict(set)
        phone_pages: dict[str, set[str]] = defaultdict(set)
        identity = "unverified"
        observed_at = (now or datetime.now(UTC)).astimezone(UTC).isoformat()
        company_name = str(company.get("empresa") or "").lstrip("'").strip()
        name = (
            unicodedata.normalize("NFKD", company_name)
            .encode("ascii", "ignore")
            .decode()
            .casefold()
        )
        tokens = set(re.findall(r"[a-z0-9]{4,}", name))
        for _ in range(4):
            if not pages:
                break
            url = pages.pop(0)
            if url in visited:
                continue
            visited.add(url)
            if not robots.can_fetch(self.USER_AGENT, url):
                continue
            try:
                response = self._get(url)
            except Exception:
                continue
            if response.status_code >= 400 or response.status_code in (
                301,
                302,
                303,
                307,
                308,
            ):
                continue
            body = str(response.text or "")[:1_000_000]
            response_headers = getattr(response, "headers", {}) or {}
            last_modified = response_headers.get("last-modified")
            page_updated_at = None
            if last_modified:
                try:
                    page_updated_at = (
                        parsedate_to_datetime(last_modified).astimezone(UTC).isoformat()
                    )
                except (TypeError, ValueError, OverflowError):
                    page_updated_at = None
            page_updates[url] = page_updated_at
            parser = _WebsiteHTMLParser()
            parser.feed(body)
            text = " ".join(parser.text)
            _jsonld_contacts(parser.jsonld, parser.emails, parser.phones)
            if company_id in _digits(body):
                identity = "cnpj_match"
            else:
                normalized_body = (
                    unicodedata.normalize("NFKD", text)
                    .encode("ascii", "ignore")
                    .decode()
                    .casefold()
                )
                if (
                    len({token for token in tokens if token in normalized_body}) >= 2
                    and identity != "cnpj_match"
                ):
                    identity = "name_match"
            page_emails = {
                value.casefold()
                for value in parser.emails
                if re.fullmatch(r"[^\s@]+@[^\s@]+\.[^\s@]+", value)
            }
            page_emails.update(
                value.casefold()
                for value in re.findall(
                    r"[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}", text, re.I
                )
            )
            page_phones = _website_phones(parser.phones, text)
            for value in page_emails:
                email_pages[value].add(url)
            for value in page_phones:
                phone_pages[value].add(url)
            for href in parser.links:
                candidate = urljoin(url, href)
                parsed = urlparse(candidate)
                if parsed.scheme != "https" or parsed.hostname != domain:
                    continue
                if re.search(
                    r"(contato|contact|fale.?conosco|about|sobre)", parsed.path, re.I
                ):
                    candidate = parsed._replace(fragment="").geturl()
                    if candidate not in visited and candidate not in pages:
                        pages.append(candidate)

        confidence = {"cnpj_match": 0.98, "name_match": 0.70, "unverified": 0.40}[
            identity
        ]
        count = int(
            self.store.add_field_observation(
                company_id=company_id,
                establishment_id=company_id,
                field_name="website",
                normalized_value=domain,
                source_value=domain,
                source_id="company_website",
                source_name="Website corporativo declarado",
                source_family="company_published"
                if identity == "cnpj_match"
                else "unverified_domain",
                source_url=f"{origin}/",
                source_updated_at=None,
                observed_at=observed_at,
                confidence=confidence,
                verification_method="same_origin_https_observation",
                metadata={
                    "identity_status": identity,
                    "freshness_basis": "observation_time",
                    "public_dns": True,
                    "robots_checked": True,
                    "reachability_tested": False,
                    "domain_discovery_method": discovery_method,
                },
            )
        )
        for field_name, page_map in (("email", email_pages), ("phone", phone_pages)):
            for value, source_pages in sorted(page_map.items()):
                normalized = normalize_field_value(field_name, value)
                if not normalized:
                    continue
                for source_page in sorted(source_pages):
                    count += int(
                        self.store.add_field_observation(
                            company_id=company_id,
                            establishment_id=company_id,
                            field_name=field_name,
                            normalized_value=normalized,
                            source_value=value,
                            source_id="company_website",
                            source_name="Website corporativo declarado",
                            source_family="company_published"
                            if identity == "cnpj_match"
                            else "unverified_domain",
                            source_url=source_page,
                            source_updated_at=page_updates.get(source_page),
                            observed_at=observed_at,
                            confidence=confidence,
                            verification_method="same_origin_contact_page",
                            metadata={
                                "identity_status": identity,
                                "pages_observed": sorted(visited),
                                "freshness_basis": "server_last_modified_header"
                                if page_updates.get(source_page)
                                else "unknown",
                                "last_modified_semantics": "page metadata; not proof that the contact itself was validated",
                                "reachability_tested": False,
                                "domain_discovery_method": discovery_method,
                            },
                        )
                    )
        return {
            "success": True,
            "domain": domain,
            "pages_observed": sorted(visited),
            "identity_status": identity,
            "emails_found": len(email_pages),
            "phones_found": len(phone_pages),
            "fields_observed": count,
        }


class FieldVerificationService:
    """Import source snapshots and produce attribute-level evidence assessments."""

    def __init__(self, store: Any) -> None:
        self.store = store

    def import_receita_contacts_csv(
        self, path: str, *, limit: int | None = None, offset: int = 0
    ) -> int:
        with open(path, encoding="utf-8-sig", newline="") as handle:
            rows = list(csv.DictReader(handle))
        inserted = 0
        if offset < 0:
            raise ValueError("offset cannot be negative")
        selected = rows[offset : offset + limit] if limit is not None else rows[offset:]
        for row in selected:
            company_id = _digits(row.get("cnpj"))
            if len(company_id) != 14:
                continue
            observed = _parse_datetime(row.get("contato_coletado_em")) or datetime.now(
                UTC
            )
            store_name = str(row.get("contato_dataset_store") or "")
            month = re.search(r"(20\d{2})-(\d{2})", store_name)
            reference_month = f"{month.group(1)}-{month.group(2)}" if month else None
            source_establishments = [
                value
                for value in str(row.get("contato_fonte_cnpjs") or "")
                .lstrip("'")
                .split(";")
                if len(_digits(value)) == 14
            ] or [company_id]
            metadata = {
                "dataset_store": store_name,
                "dataset_reference_month": reference_month,
                "freshness_basis": "dataset_reference_month"
                if reference_month
                else "unknown",
                "source_establishments": source_establishments,
            }
            try:
                phone_origins = json.loads(row.get("contato_telefone_origens") or "{}")
            except (TypeError, ValueError):
                phone_origins = {}
            try:
                email_origins = json.loads(row.get("contato_email_origens") or "{}")
            except (TypeError, ValueError):
                email_origins = {}
            call_phones = str(row.get("telefone_ligacao") or "").lstrip("'").split(";")
            whatsapp_phones = (
                str(row.get("telefone_whatsapp") or "").lstrip("'").split(";")
            )
            phone_channels = {
                value: [
                    channel
                    for channel, collection in (
                        ("phone", call_phones),
                        ("whatsapp", whatsapp_phones),
                    )
                    if value in collection
                ]
                for value in dict.fromkeys(call_phones + whatsapp_phones)
                if value
            }
            values = {
                "phone": list(phone_channels.items()),
                "email": [
                    (value, ["email"])
                    for value in str(row.get("email") or "").split(";")
                    if value
                ],
                "company_name": [
                    (str(row.get("empresa") or "").lstrip("'"), ["company_profile"])
                ],
                "city": [(str(row.get("cidade") or ""), ["company_profile"])],
                "state": [(str(row.get("uf") or ""), ["company_profile"])],
            }
            for field_name, field_values in values.items():
                for raw, channels in field_values:
                    normalized = normalize_field_value(field_name, raw)
                    if not normalized:
                        continue
                    origin_map = (
                        phone_origins if field_name == "phone" else email_origins
                    )
                    establishment_ids = [
                        _digits(value)
                        for value in origin_map.get(normalized, [])
                        if len(_digits(value)) == 14
                    ]
                    if not establishment_ids and field_name in (
                        "company_name",
                        "city",
                        "state",
                    ):
                        establishment_ids = [company_id]
                    for establishment_id in dict.fromkeys(establishment_ids) or [None]:
                        inserted += int(
                            self.store.add_field_observation(
                                company_id=company_id,
                                establishment_id=establishment_id,
                                field_name=field_name,
                                normalized_value=normalized,
                                source_value=str(raw).strip(),
                                source_id="receita_federal_cnpj_open_data",
                                source_name="Receita Federal - Dados Abertos do CNPJ",
                                source_family="public_registry",
                                source_url="https://www.gov.br/receitafederal/pt-br/acesso-a-informacao/dados-abertos/cadastros/cnpj",
                                source_updated_at=None,
                                observed_at=observed.isoformat(),
                                confidence=0.90,
                                verification_method="official_monthly_dataset",
                                metadata={**metadata, "available_channels": channels},
                            )
                        )
        return inserted

    def import_source_result(
        self,
        company_id: str,
        result: Mapping[str, Any],
        *,
        default_confidence: float = 0.78,
    ) -> int:
        inserted = 0
        field_values = dict(result.get("fields") or {})
        if result.get("additional_phones"):
            field_values["phone"] = [
                field_values.get("phone"),
                *result["additional_phones"],
            ]
        confidence = float(result.get("confidence", default_confidence))
        for field_name, raw_values in field_values.items():
            values = raw_values if isinstance(raw_values, list) else [raw_values]
            for raw in values:
                normalized = normalize_field_value(field_name, raw)
                if not normalized:
                    continue
                inserted += int(
                    self.store.add_field_observation(
                        company_id=company_id,
                        establishment_id=str(
                            result.get("establishment_id") or company_id
                        ),
                        field_name=field_name,
                        normalized_value=normalized,
                        source_value=str(raw),
                        source_id=str(result["source_id"]),
                        source_name=str(result["source_name"]),
                        source_family=str(result["source_family"]),
                        source_url=str(result["source_url"]),
                        source_updated_at=result.get("source_updated_at"),
                        observed_at=str(result["observed_at"]),
                        confidence=confidence,
                        verification_method=str(result["verification_method"]),
                        metadata=dict(result.get("metadata") or {}),
                    )
                )
        return inserted

    def import_cnpjws_result(self, company_id: str, result: Mapping[str, Any]) -> int:
        return self.import_source_result(company_id, result, default_confidence=0.78)

    def build_report(
        self, company_ids: list[str], *, now: datetime | None = None
    ) -> dict[str, Any]:
        companies = []
        source_ids_present: set[str] = set()
        source_families_present: set[str] = set()
        for company_id in dict.fromkeys(_digits(value) for value in company_ids):
            if len(company_id) != 14:
                continue
            observations = self.store.list_field_observations(company_id)
            source_ids_present.update(
                str(item["source_id"]) for item in observations if item.get("source_id")
            )
            source_families_present.update(
                str(item["source_family"])
                for item in observations
                if item.get("source_family")
            )
            fields = {
                field: assess_field_observations(field, observations, now=now)
                for field in sorted({item["field_name"] for item in observations})
            }
            establishments = {}
            for establishment_id in sorted(
                {
                    item["establishment_id"]
                    for item in observations
                    if item.get("establishment_id")
                }
            ):
                scoped = [
                    item
                    for item in observations
                    if item.get("establishment_id") == establishment_id
                ]
                establishments[establishment_id] = {
                    field: assess_field_observations(field, scoped, now=now)
                    for field in sorted({item["field_name"] for item in scoped})
                }
            companies.append(
                {
                    "company_id": company_id,
                    "fields": fields,
                    "establishments": establishments,
                }
            )
        counts: dict[str, dict[str, int]] = defaultdict(lambda: defaultdict(int))
        for company in companies:
            for field, assessment in company["fields"].items():
                counts[field][assessment["status"]] += 1
        return {
            "generated_at": (now or datetime.now(UTC)).astimezone(UTC).isoformat(),
            "companies_assessed": len(companies),
            "source_ids_present": sorted(source_ids_present),
            "source_families_present": sorted(source_families_present),
            "automatic_replacement_allowed": False,
            "status_counts": {
                field: dict(value) for field, value in sorted(counts.items())
            },
            "companies": companies,
        }
