import csv
import json

import pytest
from app.application.prospecting.review_sample import generate_review_sample


def _campaign(path):
    fields = ["empresa", "cnpj", "cidade", "setor", "score_fit", "telefone_ligacao", "telefone_whatsapp", "email", "contato_supressao_status"]
    with path.open("w", encoding="utf-8", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=fields)
        writer.writeheader()
        for city_index, city in enumerate(("FLORIANOPOLIS", "PALHOCA", "SAO JOSE", "BIGUACU")):
            for index in range(8):
                writer.writerow({
                    "empresa": f"Empresa {city_index}-{index}",
                    "cnpj": f"{city_index + 1:02d}{index + 1:012d}",
                    "cidade": city,
                    "setor": f"Setor {city_index}-{index}",
                    "score_fit": "100",
                    "telefone_ligacao": "+5548999999999" if index % 2 == 0 else "",
                    "telefone_whatsapp": "+5548999999999" if index % 2 == 0 else "",
                    "email": f"contato{index}@example.com" if index % 3 else "",
                    "contato_supressao_status": "sem_bloqueio_registrado",
                })


def test_review_sample_is_deterministic_stratified_and_explicitly_not_authorized(tmp_path):
    source = tmp_path / "campaign.csv"
    output = tmp_path / "review.csv"
    manifest = tmp_path / "review.json"
    _campaign(source)
    original = source.read_bytes()

    report = generate_review_sample(source, output, manifest)

    with output.open(encoding="utf-8", newline="") as handle:
        rows = list(csv.DictReader(handle))
    audit = json.loads(manifest.read_text(encoding="utf-8"))
    assert len(rows) == 20
    assert len({row["cnpj"] for row in rows}) == 20
    assert len({row["setor"] for row in rows}) == 20
    assert {city: sum(row["cidade"] == city for row in rows) for city in {r["cidade"] for r in rows}} == {
        "FLORIANOPOLIS": 5, "PALHOCA": 5, "SAO JOSE": 5, "BIGUACU": 5,
    }
    assert all(row["revisao_status"] == "pendente" for row in rows)
    assert all(row["contato_autorizado"] == "não" for row in rows)
    assert all(row["proximo_passo"] for row in rows)
    assert audit["selected_rows"] == 20
    assert audit["contact_authorized"] is False
    assert report.selected_rows == 20
    assert source.read_bytes() == original


def test_review_sample_fails_closed_when_city_or_sector_quotas_cannot_be_met(tmp_path):
    source = tmp_path / "small.csv"
    output = tmp_path / "review.csv"
    manifest = tmp_path / "review.json"
    _campaign(source)
    with source.open(encoding="utf-8", newline="") as handle:
        rows = list(csv.DictReader(handle))
    for row in rows:
        row["setor"] = "one sector"
    with source.open("w", encoding="utf-8", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=rows[0].keys())
        writer.writeheader()
        writer.writerows(rows)

    with pytest.raises(ValueError, match="unique sectors"):
        generate_review_sample(source, output, manifest)
    assert not output.exists()
    assert not manifest.exists()


def test_review_sample_never_overwrites_an_existing_human_review(tmp_path):
    source = tmp_path / "campaign.csv"
    output = tmp_path / "review.csv"
    manifest = tmp_path / "review.json"
    _campaign(source)
    output.write_text("human edits must survive\n", encoding="utf-8")

    with pytest.raises(FileExistsError, match="already exists"):
        generate_review_sample(source, output, manifest)

    assert output.read_text(encoding="utf-8") == "human edits must survive\n"
    assert not manifest.exists()


def test_review_sample_neutralizes_spreadsheet_formulas_from_registry_fields(tmp_path):
    source = tmp_path / "campaign.csv"
    output = tmp_path / "review.csv"
    manifest = tmp_path / "review.json"
    _campaign(source)
    with source.open(encoding="utf-8", newline="") as handle:
        rows = list(csv.DictReader(handle))
    rows[2]["empresa"] = '=HYPERLINK("https://bad.example","click")'
    rows[2]["setor"] = "=1+1"
    with source.open("w", encoding="utf-8", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=rows[0].keys())
        writer.writeheader()
        writer.writerows(rows)

    generate_review_sample(source, output, manifest)

    with output.open(encoding="utf-8", newline="") as handle:
        selected = list(csv.DictReader(handle))
    formula_row = next(row for row in selected if row["cnpj"] == rows[2]["cnpj"])
    assert formula_row["empresa"].startswith("'=HYPERLINK")
    assert formula_row["setor"] == "'=1+1"
