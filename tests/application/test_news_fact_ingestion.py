"""WM-FACT-LINKS-01 slice 2: desktop news flow -> assertions.

Fixtures are realistic PT-BR headlines (war, price, market, climate)
in the exact item shape ``jarvis_daily_briefing.parse_news_rss``
produces: title, source, url, published_at.
"""

from __future__ import annotations

from datetime import datetime, timezone

from app.application.services.news_fact_ingestion import (
    NewsFactIngestor,
    extract_assertions,
    infer_source_class,
    parse_pt_number,
    publisher_domain_for,
    title_similarity,
)
from app.domain.intelligence.fact_links import SourceClass, project_assertions

NOW = datetime(2026, 12, 26, 15, 0, tzinfo=timezone.utc)


def _item(title: str, source: str, url: str) -> dict:
    return {
        "title": title,
        "source": source,
        "url": url,
        "published_at": "2026-12-26T14:30:00+00:00",
    }


def _briefing(topic: str, items: list[dict]) -> dict:
    return {"topics": [{"id": topic, "items": items}]}


def test_bolsa_headline_becomes_percent_change_assertion() -> None:
    ingestor = NewsFactIngestor()
    result = ingestor.ingest_briefing(
        _briefing(
            "economia",
            [
                _item(
                    "Ibovespa fecha em alta de 1,24% e renova recorde",
                    "Valor Econômico",
                    "https://news.google.com/rss/articles/abc",
                )
            ],
        ),
        observed_at=NOW,
    )
    assert len(result.observations) == 1
    assert len(result.assertions) == 1
    assertion = result.assertions[0]
    assert assertion.entity_id == "index:ibovespa"
    assert assertion.predicate == "percent_change"
    assert assertion.value.number == 1.24
    assert assertion.value.unit == "%"
    assert assertion.evidence_ref.startswith("news-observation:")
    profile = assertion.confidence
    assert profile is not None
    assert profile.source_reliability is not None
    assert profile.source_reliability.value == 0.20
    assert profile.source_reliability.method == "source-class-default"
    assert profile.observation_confidence is not None
    assert profile.observation_confidence.value == 1.0
    # Slice 4: declared methods for identity and assertion.
    assert profile.identity_match_confidence is not None
    assert profile.identity_match_confidence.method == "gazetteer-unambiguous-match"
    assert profile.assertion_confidence is not None
    assert profile.assertion_confidence.method == "assertion-completeness"


def test_price_headline_with_brl_value() -> None:
    ingestor = NewsFactIngestor()
    result = ingestor.ingest_items(
        [
            (
                "economia",
                _item(
                    "Dólar fecha a R$ 5,42 com pressão externa",
                    "Agência Brasil",
                    "https://agenciabrasil.ebc.com.br/economia/noticia/1",
                ),
            )
        ],
        observed_at=NOW,
    )
    assert len(result.assertions) == 1
    assertion = result.assertions[0]
    assert assertion.entity_id == "currency:dolar"
    assert assertion.predicate == "price"
    assert assertion.value.number == 5.42
    assert assertion.value.unit == "BRL"


def test_war_headline_becomes_event_occurred() -> None:
    ingestor = NewsFactIngestor()
    result = ingestor.ingest_items(
        [
            (
                "guerra",
                _item(
                    "Ataque aéreo atinge infraestrutura de energia na Ucrânia",
                    "Reuters",
                    "https://www.reuters.com/world/europe/1",
                ),
            )
        ],
        observed_at=NOW,
    )
    assert len(result.assertions) == 1
    assertion = result.assertions[0]
    assert assertion.entity_id == "country:ucrania"
    assert assertion.predicate == "event_occurred"
    assert assertion.value.text == "ataque_aereo"


def test_climate_alert_headline() -> None:
    ingestor = NewsFactIngestor()
    result = ingestor.ingest_items(
        [
            (
                "clima",
                _item(
                    "Defesa Civil emite alerta vermelho para Florianópolis",
                    "NSC Total",
                    "https://www.nsctotal.com.br/noticias/1",
                ),
            )
        ],
        observed_at=NOW,
    )
    assert len(result.assertions) == 1
    assertion = result.assertions[0]
    assert assertion.entity_id == "city:florianopolis"
    assert assertion.predicate == "alert_level"
    assert assertion.value.text == "vermelho"


def test_new_source_is_born_unknown_quarantined_at_020() -> None:
    ingestor = NewsFactIngestor()
    result = ingestor.ingest_items(
        [
            (
                "mundo",
                _item(
                    "Petróleo sobe 2,5% após tensão no Oriente Médio",
                    "Portal Desconhecido",
                    "https://portal-desconhecido.example/noticia",
                ),
            )
        ],
        observed_at=NOW,
    )
    assert len(result.new_sources) == 1
    source = result.new_sources[0]
    assert source.source_class is SourceClass.UNKNOWN
    assert source.quarantined is True
    assert source.can_sustain is False
    assert source.reliability.value == 0.20
    # Quarantined assertion exists as evidence but sustains no state.
    projection = project_assertions(
        result.assertions,
        scope_id=ingestor.scope_id,
        sustaining_source_ids=frozenset(),
        now=NOW,
    )
    assert all(
        entry.vigente_assertion_id is None for entry in projection.current_state
    )
    assert projection.change_events == ()


def test_official_domain_infers_official_class() -> None:
    assert infer_source_class("gov.br") is SourceClass.OFFICIAL
    assert infer_source_class("www.planalto.gov.br") is SourceClass.OFFICIAL
    assert infer_source_class("x.com") is SourceClass.SOCIAL
    assert infer_source_class("news.google.com") is SourceClass.AGGREGATOR
    assert infer_source_class("g1.globo.com") is SourceClass.UNKNOWN


def test_google_news_link_registers_publisher_not_aggregator() -> None:
    domain = publisher_domain_for(
        "https://news.google.com/rss/articles/xyz", "Valor Econômico"
    )
    assert domain == "valor-economico.publisher"


def test_republications_are_one_origin_with_propagations() -> None:
    ingestor = NewsFactIngestor()
    title = "Ibovespa fecha em alta de 1,24% e renova recorde histórico"
    items = [
        ("economia", _item(title, "Veículo A", "https://a.example/1")),
        ("economia", _item(title, "Veículo B", "https://b.example/2")),
        (
            "economia",
            _item(
                "Ibovespa fecha em alta de 1,24% e renova recorde historico",
                "Veículo C",
                "https://c.example/3",
            ),
        ),
    ]
    result = ingestor.ingest_items(items, observed_at=NOW)
    assert len(result.observations) == 3
    assert len(result.assertions) == 1
    assert len(result.propagations) == 2
    assert len(ingestor.origins) == 1
    origin = ingestor.origins[0]
    assert origin.outlet_count == 3
    assert origin.independent_origin_count == 1
    # Quarantined sources never enter the quorum (finding C).
    assert ingestor.independent_origin_count("index:ibovespa", "percent_change") == 0


def test_independent_stories_count_as_two_origins() -> None:
    ingestor = NewsFactIngestor()
    items = [
        (
            "economia",
            _item(
                "Ibovespa fecha em alta de 1,24% e renova recorde",
                "Veículo A",
                "https://a.example/1",
            ),
        ),
        (
            "economia",
            _item(
                "Ibovespa sobe 1,24% impulsionado por bancos e commodities",
                "Veículo B",
                "https://b.example/2",
            ),
        ),
    ]
    result = ingestor.ingest_items(items, observed_at=NOW)
    assert len(result.assertions) == 2
    assert result.propagations == ()
    assert ingestor.independent_origin_count("index:ibovespa", "percent_change") == 0


def test_unresolved_headline_is_residue_never_assertion() -> None:
    ingestor = NewsFactIngestor()
    result = ingestor.ingest_items(
        [
            (
                "tecnologia",
                _item(
                    "Nova ferramenta de produtividade chega ao mercado brasileiro",
                    "Tech Hoje",
                    "https://techhoje.example/1",
                ),
            ),
            (
                "economia",
                _item(
                    "Ibovespa tem dia movimentado com investidores atentos",
                    "Veículo A",
                    "https://a.example/9",
                ),
            ),
        ],
        observed_at=NOW,
    )
    assert result.assertions == ()
    assert len(result.residue) == 2
    reasons = {record.reason for record in result.residue}
    assert reasons == {"no_gazetteer_entity", "no_unambiguous_predicate"}


def test_replay_is_idempotent_duplicate() -> None:
    ingestor = NewsFactIngestor()
    briefing = _briefing(
        "economia",
        [
            _item(
                "Dólar fecha a R$ 5,42 com pressão externa",
                "Agência Brasil",
                "https://agenciabrasil.ebc.com.br/economia/noticia/1",
            )
        ],
    )
    first = ingestor.ingest_briefing(briefing, observed_at=NOW)
    second = ingestor.ingest_briefing(briefing, observed_at=NOW)
    assert len(first.assertions) == 1
    assert second.duplicates == 1
    assert second.observations == ()
    assert second.assertions == ()
    assert len(ingestor.assertions) == 1
    assert len(ingestor.sources) == 1
    assert ingestor.sources[0].items_seen == 1


def test_pt_number_parsing() -> None:
    assert parse_pt_number("5,42") == 5.42
    assert parse_pt_number("125.432") == 125432.0
    assert parse_pt_number("1.234,56") == 1234.56
    assert parse_pt_number("2") == 2.0


def test_index_level_and_magnitude_extraction() -> None:
    extractions, reason = extract_assertions(
        "Ibovespa fecha aos 125.432 pontos em sessão positiva"
    )
    assert reason is None
    assert extractions[0].predicate == "index_level"
    assert extractions[0].value.number == 125432.0
    assert extractions[0].value.unit == "pontos"

    extractions, reason = extract_assertions(
        "Terremoto de magnitude 6,1 atinge o sul da China"
    )
    assert reason is None
    assert extractions[0].entity_id == "country:china"
    assert extractions[0].predicate == "magnitude"
    assert extractions[0].value.number == 6.1


def test_ambiguous_direction_is_not_extracted() -> None:
    extractions, reason = extract_assertions(
        "Ibovespa oscila 0,8% entre alta e queda durante o pregão"
    )
    assert extractions == ()
    assert reason == "no_unambiguous_predicate"


def test_title_similarity_bounds() -> None:
    assert title_similarity("Dólar fecha em alta", "Dólar fecha em alta") == 1.0
    assert title_similarity("Dólar fecha em alta", "Chuva forte no litoral") == 0.0


def test_ambiguous_entity_attribution_is_residue() -> None:
    extractions, reason = extract_assertions(
        "Petrobras e Vale S.A sobem 3,2% no pregão desta sexta"
    )
    assert extractions == ()
    assert reason == "no_unambiguous_predicate"
