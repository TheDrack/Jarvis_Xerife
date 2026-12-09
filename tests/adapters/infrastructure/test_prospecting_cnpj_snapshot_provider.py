from datetime import UTC, datetime

import duckdb
from app.adapters.infrastructure.prospecting.cnpj_snapshot_provider import (
    CnpjSnapshotProvider,
)


def _database(path):
    connection = duckdb.connect(str(path))
    connection.execute("""
        CREATE TABLE establishments (
            cnpj_basico VARCHAR, cnpj_ordem VARCHAR, cnpj_dv VARCHAR,
            nome_fantasia VARCHAR, situacao_cadastral VARCHAR,
            tipo_logradouro VARCHAR, logradouro VARCHAR, numero VARCHAR,
            complemento VARCHAR, bairro VARCHAR, cep VARCHAR, uf VARCHAR,
            municipio VARCHAR, ddd1 VARCHAR, telefone1 VARCHAR,
            ddd2 VARCHAR, telefone2 VARCHAR, correio_eletronico VARCHAR,
            cnae_principal VARCHAR
        )
    """)
    connection.execute("""
        CREATE TABLE municipalities (codigo VARCHAR, nome VARCHAR)
    """)
    connection.execute("""
        CREATE TABLE companies (cnpj_basico VARCHAR, razao_social VARCHAR)
    """)
    connection.execute(
        "INSERT INTO establishments VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
        [
            "12345678",
            "0001",
            "90",
            "ALFA",
            "02",
            "RUA",
            "INDUSTRIAL",
            "10",
            "SALA 2",
            "CENTRO",
            "88010100",
            "SC",
            "4205407",
            "48",
            "33334444",
            "48",
            "999887766",
            "VENDAS@ALFA.COM.BR",
            "3321000",
        ],
    )
    connection.execute("INSERT INTO municipalities VALUES ('4205407','Florianópolis')")
    connection.execute(
        "INSERT INTO companies VALUES ('12345678','ALFA INDUSTRIA LTDA')"
    )
    connection.close()


def test_snapshot_provider_returns_exact_establishment_fields_and_month(tmp_path):
    database = tmp_path / "prospecto-2026-11.duckdb"
    _database(database)
    provider = CnpjSnapshotProvider(database)
    results = provider.fetch_many(
        ["12345678000190", "12345678000190", "12345678000298"],
        now=datetime(2026, 11, 18, tzinfo=UTC),
    )
    result = results["12345678000190"]
    provider.close()

    assert len(results) == 1
    assert result["source_id"] == "receita_federal_cnpj_open_data"
    assert result["metadata"]["dataset_reference_month"] == "2026-11"
    assert result["fields"]["legal_name"] == "ALFA INDUSTRIA LTDA"
    assert result["fields"]["registration_status"] == "Ativa"
    assert result["fields"]["city"] == "Florianópolis"
    assert result["fields"]["address"] == "RUA INDUSTRIAL 10 SALA 2 CENTRO"
    assert result["additional_phones"] == ["+554833334444", "+5548999887766"]


def test_snapshot_provider_returns_empty_for_unknown_establishment(tmp_path):
    database = tmp_path / "prospecto-2026-11.duckdb"
    _database(database)
    provider = CnpjSnapshotProvider(database)
    assert provider.fetch("12345678000298") == {}
    provider.close()
