import csv
from pathlib import Path

import pytest

from app.adapters.infrastructure.prospecting.cnpj_open_data import CnpjOpenDataAdapter, CnpjOpenDataFiles
from app.adapters.infrastructure.prospecting.cnpj_store import (
    CnpjStoreBuilder,
    CnpjStoreFiles,
    CnpjStoreProvider,
)
from app.domain.prospecting.contracts import RegistryPresence
from app.domain.prospecting.discovery import DiscoveryQuery

ESTABLISHMENT_COLUMNS = 30


def establishment(
    *,
    basico: str = "12345678",
    ordem: str = "0001",
    dv: str = "90",
    fantasia: str = "Alfa Serralheria",
    situacao: str = "02",
    cnae: str = "4120400",
    secundario: str = "",
    uf: str = "SC",
    municipio: str = "8000",
    abertura: str = "20200115",
    tipo: str = "1",
    bairro: str = "Centro",
    cep: str = "88010000",
) -> list[str]:
    row = [""] * ESTABLISHMENT_COLUMNS
    row[0], row[1], row[2], row[3] = basico, ordem, dv, tipo
    row[4], row[5], row[11], row[12] = fantasia, situacao, cnae, secundario
    row[10] = abertura
    row[13], row[14], row[15], row[16] = "RUA", "DAS FLORES", "100", "SALA 2"
    row[17], row[18] = bairro, cep
    row[19], row[20] = uf, municipio
    return row


def company_row(basico: str = "12345678", razao: str = "ALFA SERRALHERIA LTDA", *, natureza: str = "2062", capital: str = "100000,00", porte: str = "03") -> list[str]:
    return [basico, razao, natureza, "49", capital, porte, ""]


def write_csv(path: Path, rows: list[list[str]]) -> Path:
    with path.open("w", encoding="latin-1", newline="") as handle:
        csv.writer(handle, delimiter=";").writerows(rows)
    return path


def build_files(
    directory: Path,
    establishments: list[list[str]],
    companies: list[list[str]],
) -> CnpjStoreFiles:
    directory.mkdir(parents=True, exist_ok=True)
    return CnpjStoreFiles(
        establishments=(write_csv(directory / "Estabelecimentos0.csv", establishments),),
        companies=(write_csv(directory / "Empresas0.csv", companies),),
        municipalities=write_csv(
            directory / "Municipios.csv",
            [["8000", "SAO JOSE"], ["8100", "FLORIANOPOLIS"], ["9000", "PORTO ALEGRE"]],
        ),
        cnaes=write_csv(
            directory / "Cnaes.csv",
            [["4120400", "CONSTRUCAO DE EDIFICIOS"], ["6201500", "SOFTWARE"]],
        ),
    )


def query(**overrides) -> DiscoveryQuery:
    values = dict(uf="SC", municipalities=("São José",), cnae_prefixes=("4120",))
    values.update(overrides)
    return DiscoveryQuery(**values)


def sample_files(tmp_path: Path) -> CnpjStoreFiles:
    return build_files(
        tmp_path / "data",
        [
            establishment(),
            establishment(basico="87654321", fantasia="Beta Obras"),
            establishment(basico="55555555", fantasia="Inativa", situacao="08"),
            establishment(basico="44444444", fantasia="Outra Cidade", municipio="8100"),
            establishment(basico="33333333", fantasia="Outro Estado", uf="PR"),
            establishment(basico="22222222", fantasia="********", cnae="4120400"),
        ],
        [
            company_row(),
            company_row("87654321", "BETA OBRAS LTDA"),
            company_row("55555555", "INATIVA LTDA"),
            company_row("44444444", "OUTRA CIDADE LTDA"),
            company_row("33333333", "OUTRO ESTADO LTDA"),
            company_row("22222222", "********"),
        ],
    )


def test_build_keeps_only_the_requested_scope_and_reports_counts(tmp_path):
    files = sample_files(tmp_path)
    report = CnpjStoreBuilder(tmp_path / "store.duckdb", scope_ufs=("SC",)).build(files)

    assert report.establishment_rows == 5  # everything except the PR row
    assert report.company_rows == 5
    assert report.ingested_files == ("Estabelecimentos0.csv", "Empresas0.csv")
    assert report.skipped_files == ()


def test_store_provider_matches_the_csv_adapter(tmp_path):
    files = sample_files(tmp_path)
    database = tmp_path / "store.duckdb"
    CnpjStoreBuilder(database, scope_ufs=("SC",)).build(files)

    csv_result = CnpjOpenDataAdapter(
        CnpjOpenDataFiles(
            establishments=files.establishments[0],
            companies=files.companies[0],
            municipalities=files.municipalities,
            cnaes=files.cnaes,
        )
    ).discover(query())
    store_result = CnpjStoreProvider(database).discover(query())

    csv_companies = sorted(c.cnpj for c in csv_result.companies)
    store_companies = sorted(c.cnpj for c in store_result.companies)
    assert store_companies == csv_companies == ["12345678000190", "87654321000190"]
    assert store_result.matched_rows == csv_result.matched_rows
    assert store_result.truncated is False
    company = store_result.companies[0]
    assert company.street_type == "RUA"
    assert company.street_name == "DAS FLORES"
    assert company.street_number == "100"
    assert company.address_complement == "SALA 2"
    assert company.geocoding_address == "RUA DAS FLORES 100, SALA 2, Centro, SAO JOSE, SC, 88010000, Brasil"
    assert csv_result.companies[0].geocoding_address == company.geocoding_address
    assert csv_result.companies[0].geocoding_address is not None
    assert "postal_address" in company.evidence[0].supports_fields
    assert len(company.evidence[0].supports_fields) <= 20


def test_masked_names_and_inactive_rows_are_excluded(tmp_path):
    files = sample_files(tmp_path)
    database = tmp_path / "store.duckdb"
    CnpjStoreBuilder(database, scope_ufs=("SC",)).build(files)

    active = CnpjStoreProvider(database).discover(query())
    everything = CnpjStoreProvider(database).discover(query(only_active=False))

    assert all(not company.company_name.startswith("*") for company in active.companies)
    assert all(not company.company_name.startswith("*") for company in everything.companies)
    assert len(everything.companies) >= len(active.companies)


def test_rebuild_skips_files_already_ingested(tmp_path):
    files = sample_files(tmp_path)
    database = tmp_path / "store.duckdb"
    builder = CnpjStoreBuilder(database, scope_ufs=("SC",))

    builder.build(files)
    second = builder.build(files)

    assert second.ingested_files == ()
    assert set(second.skipped_files) == {"Estabelecimentos0.csv", "Empresas0.csv"}
    assert second.establishment_rows == 5


def test_discovery_uses_one_filtered_scan_for_count_and_page(tmp_path):
    files = sample_files(tmp_path)
    database = tmp_path / "single-pass.duckdb"
    CnpjStoreBuilder(database, scope_ufs=("SC",)).build(files)
    provider = CnpjStoreProvider(database)
    connection = provider._connect()
    statements = []

    class RecordingConnection:
        def execute(self, statement, parameters=None):
            statements.append(statement)
            if parameters is None:
                return connection.execute(statement)
            return connection.execute(statement, parameters)

        def close(self):
            connection.close()

    provider._connect = lambda: RecordingConnection()

    result = provider.discover(query(limit=1))

    assert len(result.companies) == 1
    # matched_rows counts the establishments on this page, like the CSV adapter
    # (limit=1 scans a single establishment); the total across the whole slice
    # is the sum over pages, which the campaign collection does.
    assert result.matched_rows == 1
    assert result.truncated is True
    assert not any(
        "SELECT count(*) FROM establishments" in statement
        for statement in statements
    )

def test_truncation_is_reported_with_the_ordering_caveat(tmp_path):
    files = sample_files(tmp_path)
    database = tmp_path / "store.duckdb"
    CnpjStoreBuilder(database, scope_ufs=("SC",)).build(files)

    result = CnpjStoreProvider(database).discover(query(limit=1))

    assert len(result.companies) == 1
    assert result.truncated is True
    assert result.next_cursor is not None
    # The page count includes the masked establishment even though it is not delivered.
    assert result.matched_rows == 1
    assert any("CNPJ base order" in note for note in result.notes)


def test_discovery_count_and_page_ignore_duplicate_lookup_keys(tmp_path):
    files = build_files(
        tmp_path / "data",
        [
            establishment(),
            establishment(basico="87654321", fantasia="Beta Obras"),
        ],
        [
            company_row(),
            company_row("87654321", "BETA OBRAS LTDA"),
        ],
    )
    write_csv(
        files.municipalities,
        [["8000", "SAO JOSE"], ["8000", "SAO JOSE"]],
    )
    write_csv(
        files.cnaes,
        [["4120400", "CONSTRUCAO DE EDIFICIOS"], ["4120400", "CONSTRUCAO DE EDIFICIOS"]],
    )
    database = tmp_path / "duplicate-lookups.duckdb"
    CnpjStoreBuilder(database, scope_ufs=("SC",)).build(files)

    result = CnpjStoreProvider(database).discover(query(limit=2))

    assert [company.company_name for company in result.companies] == [
        "Alfa Serralheria",
        "Beta Obras",
    ]
    assert result.matched_rows == 2
    assert result.truncated is False
    assert result.next_cursor is None

def test_unknown_municipality_returns_an_explanation(tmp_path):
    files = sample_files(tmp_path)
    database = tmp_path / "store.duckdb"
    CnpjStoreBuilder(database, scope_ufs=("SC",)).build(files)

    result = CnpjStoreProvider(database).discover(query(municipalities=("Cidade Inexistente",)))

    assert result.companies == ()
    assert any("municipality" in note for note in result.notes)


def test_missing_source_files_and_missing_database_raise(tmp_path):
    builder = CnpjStoreBuilder(tmp_path / "store.duckdb", scope_ufs=("SC",))
    empty = CnpjStoreFiles(
        establishments=(tmp_path / "nao-existe.csv",),
        companies=(tmp_path / "nao-existe2.csv",),
        municipalities=tmp_path / "nao-existe3.csv",
        cnaes=tmp_path / "nao-existe4.csv",
    )

    with pytest.raises(FileNotFoundError):
        builder.build(empty)
    with pytest.raises(FileNotFoundError):
        CnpjStoreProvider(tmp_path / "sem-store.duckdb").discover(query())


def test_secondary_activity_matches_and_can_be_disabled(tmp_path):
    files = build_files(
        tmp_path,
        [establishment(cnae="4618401", secundario="4120400,4399103")],
        [company_row()],
    )
    database = tmp_path / "store.duckdb"
    CnpjStoreBuilder(database, scope_ufs=("SC",)).build(files)
    provider = CnpjStoreProvider(database)

    assert len(provider.discover(query()).companies) == 1
    assert provider.discover(query(include_secondary_cnae=False)).companies == ()


def test_store_pages_through_the_whole_slice_like_the_csv_adapter(tmp_path):
    rows = [
        establishment(basico=f"{index:08d}", fantasia=f"Empresa {index}")
        for index in range(5)
    ]
    companies = [company_row(f"{index:08d}", f"EMPRESA {index} LTDA") for index in range(5)]
    files = build_files(tmp_path, rows, companies)
    database = tmp_path / "store.duckdb"
    CnpjStoreBuilder(database, scope_ufs=("SC",)).build(files)
    provider = CnpjStoreProvider(database)

    first = provider.discover(query(limit=2))
    second = provider.discover(query(limit=2, after_cnpj_basico=first.next_cursor))
    third = provider.discover(query(limit=2, after_cnpj_basico=second.next_cursor))

    assert [company.company_name for company in first.companies] == ["Empresa 0", "Empresa 1"]
    assert [company.company_name for company in second.companies] == ["Empresa 2", "Empresa 3"]
    assert [company.company_name for company in third.companies] == ["Empresa 4"]
    assert first.next_cursor == "00000001"
    assert second.next_cursor == "00000003"
    assert third.next_cursor is None
    assert [first.matched_rows, second.matched_rows, third.matched_rows] == [2, 2, 1]
    assert sum((first.matched_rows, second.matched_rows, third.matched_rows)) == 5
    assert third.truncated is False


def test_bulk_registry_presence_lookup_matches_exact_cnpj_and_normalizes_input(tmp_path):
    files = sample_files(tmp_path)
    database = tmp_path / "bulk-lookup.duckdb"
    CnpjStoreBuilder(database, scope_ufs=("SC",)).build(files)

    found = CnpjStoreProvider(database).lookup_company_presence(
        ["123.456.780/0019-0", "44444444000190", "invalid"]
    )

    assert found == {"12345678000190", "44444444000190"}

def test_lookup_finds_a_cnpj_outside_the_campaign_filter(tmp_path):
    files = sample_files(tmp_path)
    database = tmp_path / "store.duckdb"
    CnpjStoreBuilder(database, scope_ufs=("SC",)).build(files)
    provider = CnpjStoreProvider(database)

    # This establishment is in Florianópolis, outside the query slice, and the lookup
    # must still find it: existence in the registry is not the same as fitting a filter.
    found = provider.lookup_company("44444444000190")
    assert found is not None
    assert found.company_name == "Outra Cidade"
    assert found.registry_presence is RegistryPresence.FOUND
    assert found.company_size == "03"
    assert found.legal_nature == "2062"
    assert found.capital_social == "100000,00"
    assert found.geocoding_address is not None
    assert "RUA DAS FLORES 100" in found.geocoding_address
    assert provider.lookup_company("99999999000199") is None
    assert provider.lookup_company("123") is None


def test_scope_requires_at_least_one_state(tmp_path):
    with pytest.raises(ValueError):
        CnpjStoreBuilder(tmp_path / "store.duckdb", scope_ufs=())



def test_advanced_filters_use_company_and_establishment_columns(tmp_path):
    files = build_files(
        tmp_path,
        [establishment(bairro="Trindade", cep="88036000", abertura="20240110", tipo="1")],
        [company_row(natureza="2062", capital="250000,00", porte="03")],
    )
    database = tmp_path / "advanced.duckdb"
    CnpjStoreBuilder(database, scope_ufs=("SC",)).build(files)
    result = CnpjStoreProvider(database).discover(query(
        neighborhoods=("Trindade",),
        postal_codes=("88036-000",),
        opened_from="20240101",
        opened_to="20241231",
        establishment_types=("1",),
        company_sizes=("03",),
        legal_natures=("2062",),
        capital_min=200000,
        capital_max=300000,
    ))

    assert len(result.companies) == 1
    company = result.companies[0]
    assert company.company_size == "03"
    assert company.legal_nature == "2062"
    assert company.capital_social == "250000,00"
    assert company.opening_date == "20240110"
    assert company.neighborhood == "Trindade"
    assert company.postal_code == "88036000"


def test_simples_and_mei_filters_require_the_auxiliary_dataset(tmp_path):
    files = sample_files(tmp_path)
    database = tmp_path / "without-simples.duckdb"
    CnpjStoreBuilder(database, scope_ufs=("SC",)).build(files)

    with pytest.raises(RuntimeError, match="Simples/MEI"):
        CnpjStoreProvider(database).discover(query(simples_only=True))


def test_discovery_query_rejects_invalid_date_and_capital_ranges():
    with pytest.raises(ValueError):
        query(opened_from="2025-01-01")
    with pytest.raises(ValueError, match="capital_min"):
        query(capital_min=200, capital_max=100)


def test_simples_and_mei_filters_use_the_auxiliary_dataset(tmp_path):
    base = sample_files(tmp_path)
    files = CnpjStoreFiles(
        establishments=base.establishments,
        companies=base.companies,
        municipalities=base.municipalities,
        cnaes=base.cnaes,
        simples=write_csv(
            tmp_path / "Simples.csv",
            [
                ["12345678", "S", "20200101", "", "S", "20200101", ""],
                ["87654321", "S", "20200101", "", "N", "", ""],
                ["33333333", "S", "20200101", "", "S", "20200101", ""],
            ],
        ),
    )
    database = tmp_path / "with-simples.duckdb"
    CnpjStoreBuilder(database, scope_ufs=("SC",)).build(files)
    provider = CnpjStoreProvider(database)

    import duckdb
    connection = duckdb.connect(str(database), read_only=True)
    try:
        assert connection.execute("SELECT count(*) FROM simples").fetchone()[0] == 2
    finally:
        connection.close()

    simples = provider.discover(query(simples_only=True))
    mei = provider.discover(query(mei_only=True))

    assert [item.cnpj for item in simples.companies] == ["12345678000190", "87654321000190"]
    assert [item.cnpj for item in mei.companies] == ["12345678000190"]


def test_builder_ingests_company_domain_lookup_tables(tmp_path):
    base = sample_files(tmp_path)
    files = CnpjStoreFiles(
        establishments=base.establishments,
        companies=base.companies,
        municipalities=base.municipalities,
        cnaes=base.cnaes,
        legal_natures=write_csv(tmp_path / "Naturezas.csv", [["2062", "Sociedade empresária limitada"]]),
        qualifications=write_csv(tmp_path / "Qualificacoes.csv", [["49", "Sócio-administrador"]]),
        countries=write_csv(tmp_path / "Paises.csv", [["105", "Brasil"]]),
        situation_reasons=write_csv(tmp_path / "Motivos.csv", [["01", "Extinção por encerramento"]]),
    )
    database = tmp_path / "lookups.duckdb"
    CnpjStoreBuilder(database, scope_ufs=("SC",)).build(files)

    import duckdb
    connection = duckdb.connect(str(database), read_only=True)
    try:
        assert connection.execute("SELECT descricao FROM legal_natures WHERE codigo='2062'").fetchone()[0] == "Sociedade empresária limitada"
        assert connection.execute("SELECT descricao FROM qualifications WHERE codigo='49'").fetchone()[0] == "Sócio-administrador"
        assert connection.execute("SELECT descricao FROM countries WHERE codigo='105'").fetchone()[0] == "Brasil"
        assert connection.execute("SELECT descricao FROM situation_reasons WHERE codigo='01'").fetchone()[0] == "Extinção por encerramento"
    finally:
        connection.close()


def test_contact_presence_and_cadastral_status_filters_do_not_return_contact_values(tmp_path):
    row = establishment()
    row[7] = "01"
    row[9] = "105"
    row[21], row[22] = "48", "33334444"
    row[25], row[26] = "48", "33335555"
    row[27] = "CONTATO@EXEMPLO.COM"
    row[28] = "SITUACAO-ESPECIAL"
    files = build_files(tmp_path, [row], [company_row()])
    database = tmp_path / "presence.duckdb"
    CnpjStoreBuilder(database, scope_ufs=("SC",)).build(files)

    result = CnpjStoreProvider(database).discover(query(
        has_phone=True,
        has_email=True,
        has_fax=True,
        country_codes=("105",),
        reason_codes=("01",),
        special_situation_codes=("SITUACAO-ESPECIAL",),
    ))

    assert len(result.companies) == 1
    serialized = result.companies[0].model_dump(mode="json")
    assert "33334444" not in str(serialized)
    assert "CONTATO@EXEMPLO.COM" not in str(serialized)
    assert serialized["has_phone"] is True
    assert serialized["has_email"] is True
    assert serialized["has_fax"] is True


def test_omitting_optional_auxiliary_files_clears_stale_filter_data(tmp_path):
    base = sample_files(tmp_path / "base")
    files = CnpjStoreFiles(
        establishments=base.establishments,
        companies=base.companies,
        municipalities=base.municipalities,
        cnaes=base.cnaes,
        simples=write_csv(tmp_path / "Simples.csv", [["12345678", "S", "20200101", "", "S", "20200101", ""]]),
        legal_natures=write_csv(tmp_path / "Naturezas.csv", [["2062", "Sociedade limitada"]]),
    )
    database = tmp_path / "refresh.duckdb"
    builder = CnpjStoreBuilder(database, scope_ufs=("SC",))
    builder.build(files)
    builder.build(sample_files(tmp_path / "without_aux"))

    import duckdb
    connection = duckdb.connect(str(database), read_only=True)
    try:
        assert connection.execute("SELECT count(*) FROM simples").fetchone()[0] == 0
        assert connection.execute("SELECT count(*) FROM legal_natures").fetchone()[0] == 0
    finally:
        connection.close()


def test_store_provider_bounds_long_cnae_descriptions_to_the_company_contract(tmp_path):
    files = sample_files(tmp_path)
    long_description = "Comércio varejista especializado de equipamentos e suprimentos de informática e comunicação " * 3
    write_csv(
        files.cnaes,
        [["4120400", long_description], ["6201500", "SOFTWARE"]],
    )
    database = tmp_path / "long-cnae-description.duckdb"
    CnpjStoreBuilder(database, scope_ufs=("SC",)).build(files)
    provider = CnpjStoreProvider(database)

    discovered = provider.discover(query())
    looked_up = provider.lookup_company("12345678000190")

    assert discovered.companies
    assert looked_up is not None
    assert discovered.companies[0].industry == long_description[:120]
    assert looked_up.industry == long_description[:120]


def test_builder_reports_per_partition_ingestion_events_and_row_counts(tmp_path):
    from dataclasses import replace

    files = sample_files(tmp_path)
    second_establishments = write_csv(
        tmp_path / "data" / "Estabelecimentos1.csv",
        [establishment(basico="99999999", fantasia="Gama Serviços")],
    )
    second_companies = write_csv(
        tmp_path / "data" / "Empresas1.csv",
        [company_row("99999999", "GAMA SERVICOS LTDA")],
    )
    files = replace(
        files,
        establishments=(*files.establishments, second_establishments),
        companies=(*files.companies, second_companies),
    )
    events = []

    CnpjStoreBuilder(
        tmp_path / "timed.duckdb",
        scope_ufs=("SC",),
        progress_callback=lambda event, stage, item, details: events.append((event, stage, item, details)),
    ).build(files)

    completed = {(stage, item): details for event, stage, item, details in events if event == "completed"}
    assert completed[("ingest_establishments", "Estabelecimentos0.csv")]["rows"] == 5
    assert completed[("ingest_establishments", "Estabelecimentos1.csv")]["rows"] == 1
    assert completed[("ingest_companies", "Empresas0.csv")]["rows"] == 5
    assert completed[("ingest_companies", "Empresas1.csv")]["rows"] == 1


def test_store_ingests_latin1_files_with_undefined_cp1252_control_bytes(tmp_path):
    files = sample_files(tmp_path)
    source = files.establishments[0]
    raw = source.read_bytes()
    assert b"Alfa Serralheria" in raw
    source.write_bytes(raw.replace(b"Alfa Serralheria", b"Alfa\x81 Serralheria", 1))

    database = tmp_path / "store.duckdb"
    progress = []
    CnpjStoreBuilder(
        database,
        scope_ufs=("SC",),
        progress_callback=lambda event, stage, item, details: progress.append(
            (event, stage, item, details)
        ),
    ).build(files)

    import duckdb

    with duckdb.connect(str(database), read_only=True) as connection:
        stored_name = connection.execute(
            "SELECT nome_fantasia FROM establishments WHERE cnpj_basico = '12345678'"
        ).fetchone()[0]
    assert stored_name == "Alfa? Serralheria"
    establishment_completion = next(
        details for event, stage, item, details in progress
        if event == "completed" and stage == "ingest_establishments"
    )
    assert establishment_completion["encoding_replacements"] == 1
    assert not list(tmp_path.glob(".*.latin1.tmp"))


def test_new_establishment_partitions_refresh_previously_ingested_company_partitions(tmp_path):
    files = sample_files(tmp_path)
    with files.companies[0].open("a", encoding="latin-1", newline="") as handle:
        csv.writer(handle, delimiter=";").writerow(company_row("99999999", "NOVA EMPRESA LTDA"))
    database = tmp_path / "store.duckdb"
    builder = CnpjStoreBuilder(database, scope_ufs=("SC",))
    builder.build(files)

    second_establishments = write_csv(
        tmp_path / "data" / "Estabelecimentos1.csv",
        [establishment(basico="99999999", fantasia="Nova Empresa")],
    )
    expanded_files = CnpjStoreFiles(
        establishments=(*files.establishments, second_establishments),
        companies=files.companies,
        municipalities=files.municipalities,
        cnaes=files.cnaes,
    )

    report = builder.build(expanded_files)

    assert report.establishment_rows == 6
    assert report.company_rows == 6
    assert CnpjStoreProvider(database).lookup_company("99999999000190") is not None
    assert set(report.ingested_files) == {
        "Estabelecimentos1.csv", "Empresas0.csv"
    }


def test_discovery_query_rejects_exclude_mei_with_mei_only():
    with pytest.raises(ValueError, match="exclude_mei"):
        query(mei_only=True, exclude_mei=True)


def test_exclude_mei_filter_requires_the_auxiliary_dataset(tmp_path):
    files = sample_files(tmp_path)
    database = tmp_path / "without-simples-exclude-mei.duckdb"
    CnpjStoreBuilder(database, scope_ufs=("SC",)).build(files)

    with pytest.raises(RuntimeError, match="Simples/MEI"):
        CnpjStoreProvider(database).discover(query(exclude_mei=True))


def test_exclude_mei_filter_uses_the_auxiliary_dataset(tmp_path):
    base = sample_files(tmp_path)
    files = CnpjStoreFiles(
        establishments=base.establishments,
        companies=base.companies,
        municipalities=base.municipalities,
        cnaes=base.cnaes,
        simples=write_csv(
            tmp_path / "Simples.csv",
            [
                ["12345678", "S", "20200101", "", "S", "20200101", ""],
                ["87654321", "S", "20200101", "", "N", "", ""],
                ["33333333", "S", "20200101", "", "S", "20200101", ""],
            ],
        ),
    )
    database = tmp_path / "with-simples-exclude-mei.duckdb"
    CnpjStoreBuilder(database, scope_ufs=("SC",)).build(files)
    provider = CnpjStoreProvider(database)

    # Alfa (12345678) is MEI and must be excluded; Beta (87654321) is Simples
    # but not MEI and stays. Inactive, other-city and other-state rows are
    # already out of the slice.
    result = provider.discover(query(exclude_mei=True))
    assert [item.cnpj for item in result.companies] == ["87654321000190"]

    # The size filter composes with the MEI exclusion: every sample company
    # has porte 03, so restricting to 01 leaves nothing.
    assert provider.discover(query(exclude_mei=True, company_sizes=("03",))).companies
    assert provider.discover(query(exclude_mei=True, company_sizes=("01",))).companies == ()
