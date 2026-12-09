import csv
import json
from datetime import UTC, datetime

import duckdb
import pytest
from app.application.prospecting.contact_enrichment import enrich_campaign_csv
from app.application.prospecting.outreach import Channel, SQLiteOutreachStore

NOW = datetime(2026, 11, 17, 15, 30, tzinfo=UTC)


def _establishment(
    *,
    base="12345678",
    order="0001",
    kind="1",
    ddd1="48",
    phone1="33334444",
    ddd2="",
    phone2="",
    email="",
    situation="02",
):
    row = [""] * 30
    row[0], row[1], row[2], row[3] = base, order, "90", kind
    row[5] = situation
    row[19], row[20] = "SC", "8000"
    row[21], row[22] = ddd1, phone1
    row[23], row[24] = ddd2, phone2
    row[27] = email
    return row


def _store(tmp_path, rows):
    database = tmp_path / "prospecto.duckdb"
    db = duckdb.connect(str(database))
    db.execute("""CREATE TABLE establishments (
        cnpj_basico VARCHAR, cnpj_ordem VARCHAR, cnpj_dv VARCHAR, matriz_filial VARCHAR,
        nome_fantasia VARCHAR, situacao_cadastral VARCHAR, data_situacao_cadastral VARCHAR,
        motivo_situacao_cadastral VARCHAR, cidade_exterior VARCHAR, pais VARCHAR,
        data_inicio_atividade VARCHAR, cnae_principal VARCHAR, cnae_secundaria VARCHAR,
        tipo_logradouro VARCHAR, logradouro VARCHAR, numero VARCHAR, complemento VARCHAR,
        bairro VARCHAR, cep VARCHAR, uf VARCHAR, municipio VARCHAR, ddd1 VARCHAR,
        telefone1 VARCHAR, ddd2 VARCHAR, telefone2 VARCHAR, ddd_fax VARCHAR,
        telefone3 VARCHAR, correio_eletronico VARCHAR, situacao_especial VARCHAR,
        data_situacao_especial VARCHAR)""")
    db.executemany(
        "INSERT INTO establishments VALUES (" + ",".join("?" for _ in range(30)) + ")",
        rows,
    )
    db.close()
    return database


def _campaign_csv(tmp_path):
    path = tmp_path / "campaign.csv"
    with path.open("w", encoding="utf-8", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=("empresa", "cnpj", "cidade"))
        writer.writeheader()
        writer.writerow(
            {"empresa": "Empresa Alfa", "cnpj": "12345678000190", "cidade": "São José"}
        )
    return path


def _read(path):
    with path.open(encoding="utf-8", newline="") as handle:
        return next(csv.DictReader(handle))


def test_enrichment_collects_matrix_and_branch_contacts_with_field_provenance(tmp_path):
    database = _store(
        tmp_path,
        [
            _establishment(order="0001", kind="1", ddd1="", phone1="", email=""),
            _establishment(
                order="0002",
                kind="2",
                ddd1="48",
                phone1="999887766",
                ddd2="48",
                phone2="33334444",
                email=" VENDAS@EXEMPLO.COM ",
            ),
            _establishment(
                order="0003",
                kind="2",
                ddd1="48",
                phone1="999887766",
                email="vendas@exemplo.com",
            ),
        ],
    )
    output = tmp_path / "enriched.csv"

    report = enrich_campaign_csv(
        _campaign_csv(tmp_path), database, output, collected_at=NOW
    )
    row = _read(output)

    assert row["telefone_ligacao"] == "'+5548999887766;+554833334444"
    assert row["telefone_whatsapp"] == "'+5548999887766;+554833334444"
    assert row["email"] == "vendas@exemplo.com"
    assert row["contato_fonte_cnpjs"].split(";") == ["12345678000290", "12345678000390"]
    assert json.loads(row["contato_telefone_origens"]) == {
        "+5548999887766": ["12345678000290", "12345678000390"],
        "+554833334444": ["12345678000290"],
    }
    assert json.loads(row["contato_email_origens"]) == {
        "vendas@exemplo.com": ["12345678000290", "12345678000390"]
    }
    assert row["contato_fonte"] == "receita_federal_cnpj_open_data"
    assert row["contato_dataset_store"] == "prospecto.duckdb"
    assert row["contato_coletado_em"] == NOW.isoformat()
    assert row["contato_supressao_status"] == "nao_verificado"
    assert report.companies == 1
    assert report.with_phone == 1
    assert report.with_email == 1
    assert report.outreach_db_checked is False


def test_enrichment_hides_destinations_blocked_by_company_channel_or_destination(
    tmp_path,
):
    database = _store(
        tmp_path,
        [
            _establishment(order="0001", kind="1", ddd1="48", phone1="33334444"),
            _establishment(
                order="0002",
                kind="2",
                ddd1="48",
                phone1="999887766",
                email="vendas@exemplo.com",
            ),
        ],
    )
    outreach_db = tmp_path / "outreach.sqlite3"
    store = SQLiteOutreachStore(outreach_db)
    store.block_contact(
        company_id="12.345.678/0002-90",
        channel=Channel.EMAIL,
        destination="vendas@exemplo.com",
        reason="stop",
        recorded_by="operator",
    )
    store.block_contact(
        company_id="12345678",
        channel=Channel.PHONE,
        destination=None,
        reason="stop",
        recorded_by="operator",
    )
    output = tmp_path / "enriched.csv"

    report = enrich_campaign_csv(
        _campaign_csv(tmp_path),
        database,
        output,
        outreach_db=outreach_db,
        collected_at=NOW,
    )
    row = _read(output)

    assert row["telefone_ligacao"] == ""
    assert row["telefone_whatsapp"] == "'+554833334444;+5548999887766"
    assert row["email"] == ""
    assert row["contato_supressao_status"] == "bloqueio_aplicado"
    assert json.loads(row["contato_email_origens"]) == {}
    assert set(json.loads(row["contato_telefone_origens"])) == {
        "+554833334444",
        "+5548999887766",
    }
    assert report.outreach_db_checked is True
    assert report.suppressed_phone == 1
    assert report.suppressed_email == 1


def test_enrichment_separates_invalid_contacts_and_ignores_inactive_branches(tmp_path):
    database = _store(
        tmp_path,
        [
            _establishment(ddd1="4", phone1="123", email="nao-e-email"),
            _establishment(
                order="0002",
                kind="2",
                ddd1="48",
                phone1="999887766",
                email="inativa@example.com",
                situation="08",
            ),
        ],
    )
    output = tmp_path / "enriched.csv"

    report = enrich_campaign_csv(
        _campaign_csv(tmp_path), database, output, collected_at=NOW
    )
    row = _read(output)

    assert row["telefone_ligacao"] == ""
    assert row["email"] == ""
    assert row["telefone_nao_normalizado"] == "4 123"
    assert row["email_invalido"] == "nao-e-email"
    assert report.invalid_phones == 1
    assert report.invalid_emails == 1
    assert report.with_phone == 0
    assert report.with_email == 0


def test_enrichment_requires_existing_database_when_suppression_db_is_explicit(
    tmp_path,
):
    database = _store(tmp_path, [_establishment()])

    try:
        enrich_campaign_csv(
            _campaign_csv(tmp_path),
            database,
            tmp_path / "out.csv",
            outreach_db=tmp_path / "missing.sqlite3",
            collected_at=NOW,
        )
    except FileNotFoundError as error:
        assert "outreach" in str(error).lower()
    else:
        raise AssertionError("missing explicit suppression database must fail closed")


def test_enrichment_refuses_to_overwrite_or_replace_the_source_by_default(tmp_path):
    database = _store(tmp_path, [_establishment()])
    source = _campaign_csv(tmp_path)
    original = source.read_text(encoding="utf-8")
    output = tmp_path / "existing.csv"
    output.write_text("preserve this", encoding="utf-8")

    with pytest.raises(FileExistsError):
        enrich_campaign_csv(source, database, output, collected_at=NOW)
    with pytest.raises(ValueError, match="must be different"):
        enrich_campaign_csv(source, database, source, collected_at=NOW)

    assert source.read_text(encoding="utf-8") == original
    assert output.read_text(encoding="utf-8") == "preserve this"
