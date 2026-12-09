import pytest
from pathlib import Path
from types import SimpleNamespace

from scripts import prospecto_ingest


def test_ingest_cli_discovers_optional_auxiliary_datasets(tmp_path, monkeypatch, capsys):
    data = tmp_path / "receita"
    data.mkdir()
    for name in (
        "Estabelecimentos0.csv", "Empresas0.csv", "Municipios.csv", "Cnaes.csv",
        "Simples.csv", "Naturezas.csv", "Qualificacoes.csv", "Paises.csv", "Motivos.csv",
    ):
        (data / name).write_text("", encoding="utf-8")

    captured = {}

    class FakeBuilder:
        def __init__(self, database, *, scope_ufs, memory_limit, threads):
            captured["database"] = database
            captured["scope_ufs"] = scope_ufs

        def build(self, files, *, force=False):
            captured["files"] = files
            captured["force"] = force
            return SimpleNamespace(
                database=Path("store.duckdb"),
                ingested_files=(),
                skipped_files=(),
                establishment_rows=0,
                company_rows=0,
            )

    monkeypatch.setattr(prospecto_ingest, "CnpjStoreBuilder", FakeBuilder)

    assert prospecto_ingest.main([
        "--data-dir", str(data), "--db", str(tmp_path / "store.duckdb"), "--uf", "SC"
    ]) == 0

    files = captured["files"]
    assert files.simples == data / "Simples.csv"
    assert files.legal_natures == data / "Naturezas.csv"
    assert files.qualifications == data / "Qualificacoes.csv"
    assert files.countries == data / "Paises.csv"
    assert files.situation_reasons == data / "Motivos.csv"
    assert "arquivos auxiliares opcionais: 5" in capsys.readouterr().out


def test_ingest_cli_keeps_auxiliary_files_optional(tmp_path, monkeypatch):
    data = tmp_path / "receita"
    data.mkdir()
    for name in ("Estabelecimentos0.csv", "Empresas0.csv", "Municipios.csv", "Cnaes.csv"):
        (data / name).write_text("", encoding="utf-8")

    captured = {}

    class FakeBuilder:
        def __init__(self, database, *, scope_ufs, memory_limit, threads):
            pass

        def build(self, files, *, force=False):
            captured["files"] = files
            return SimpleNamespace(
                database=Path("store.duckdb"),
                ingested_files=(),
                skipped_files=(),
                establishment_rows=0,
                company_rows=0,
            )

    monkeypatch.setattr(prospecto_ingest, "CnpjStoreBuilder", FakeBuilder)
    assert prospecto_ingest.main([
        "--data-dir", str(data), "--db", str(tmp_path / "store.duckdb"), "--uf", "SC"
    ]) == 0
    assert captured["files"].simples is None
    assert captured["files"].legal_natures is None


def test_collection_manifest_discovers_all_partition_files_and_auxiliary_archives():
    from scripts.prospecto_collect import parse_propfind_manifest

    xml = b'''<?xml version="1.0"?><d:multistatus xmlns:d="DAV:">
      <d:response><d:href>/2026-11/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
      <d:response><d:href>/2026-11/Estabelecimentos0.zip</d:href><d:propstat><d:prop><d:getcontentlength>100</d:getcontentlength></d:prop></d:propstat></d:response>
      <d:response><d:href>/2026-11/Estabelecimentos1.zip</d:href><d:propstat><d:prop><d:getcontentlength>200</d:getcontentlength></d:prop></d:propstat></d:response>
      <d:response><d:href>/2026-11/Empresas0.zip</d:href><d:propstat><d:prop><d:getcontentlength>50</d:getcontentlength></d:prop></d:propstat></d:response>
      <d:response><d:href>/2026-11/Cnaes.zip</d:href><d:propstat><d:prop><d:getcontentlength>10</d:getcontentlength></d:prop></d:propstat></d:response>
    </d:multistatus>'''

    manifest = parse_propfind_manifest(xml)

    assert manifest == {
        "Estabelecimentos0.zip": 100,
        "Estabelecimentos1.zip": 200,
        "Empresas0.zip": 50,
        "Cnaes.zip": 10,
    }


def test_collection_manifest_rejects_missing_partition_in_sequence():
    from scripts.prospecto_collect import validate_partition_sequence

    with pytest.raises(ValueError, match="Estabelecimentos.*parti"):
        validate_partition_sequence({"Estabelecimentos0.zip": 1, "Estabelecimentos2.zip": 1}, "Estabelecimentos")


def test_progress_tracker_records_stage_duration_and_atomic_snapshot(tmp_path):
    from scripts.prospecto_collect import ProgressTracker

    tracker = ProgressTracker(tmp_path / "status.json", tmp_path / "events.jsonl", clock=iter([10.0, 12.5]).__next__)
    tracker.start("download", "Estabelecimentos0.zip", total_bytes=100)
    tracker.finish("download", "Estabelecimentos0.zip", bytes_done=100)

    import json
    snapshot = json.loads((tmp_path / "status.json").read_text())
    events = [json.loads(line) for line in (tmp_path / "events.jsonl").read_text().splitlines()]
    assert snapshot["last_stage"]["duration_seconds"] == 2.5
    assert events[-1]["event"] == "stage_completed"


def test_ingest_cli_rejects_a_gap_in_default_partition_discovery(tmp_path, monkeypatch, capsys):
    data = tmp_path / "receita"
    data.mkdir()
    for name in ("Estabelecimentos0.csv", "Estabelecimentos2.csv", "Empresas0.csv", "Municipios.csv", "Cnaes.csv"):
        (data / name).write_text("x", encoding="utf-8")

    class BuilderMustNotRun:
        def __init__(self, *args, **kwargs):
            raise AssertionError("builder must not run with incomplete source partitions")

    monkeypatch.setattr(prospecto_ingest, "CnpjStoreBuilder", BuilderMustNotRun)
    assert prospecto_ingest.main([
        "--data-dir", str(data), "--db", str(tmp_path / "store.duckdb"), "--uf", "SC"
    ]) == 2
    assert "partições" in capsys.readouterr().err


def test_collection_extracts_crc_verified_csv_with_atomic_replace(tmp_path):
    import zipfile
    from scripts.prospecto_collect import ProgressTracker, extract_archive

    archive_path = tmp_path / "Estabelecimentos0.zip"
    with zipfile.ZipFile(archive_path, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("Estabelecimentos0.csv", "123;456\n")
    tracker = ProgressTracker(tmp_path / "status.json", tmp_path / "events.jsonl")

    extracted = extract_archive(archive_path, tmp_path / "csv", tracker)

    assert extracted == (tmp_path / "csv" / "Estabelecimentos0.csv",)
    assert extracted[0].read_text(encoding="utf-8") == "123;456\n"
    assert not extracted[0].with_suffix(".csv.part").exists()
    assert tracker.stages[0]["stage"] == "verify_extract"


def test_collection_download_resumes_from_last_verified_byte(tmp_path, monkeypatch):
    from scripts.prospecto_collect import ProgressTracker, download_resumable

    destination = tmp_path / "Empresas0.zip"
    destination.with_suffix(".zip.part").write_bytes(b"ab")

    class FakeResponse:
        status = 206
        headers = {"Content-Range": "bytes 2-4/5"}
        def __enter__(self): return self
        def __exit__(self, *args): return None
        def read(self): return b"cde"

    def fake_urlopen(request, timeout):
        assert request.get_header("Range") == "bytes=2-4"
        return FakeResponse()

    monkeypatch.setattr("scripts.prospecto_collect.urllib.request.urlopen", fake_urlopen)
    tracker = ProgressTracker(tmp_path / "status.json", tmp_path / "events.jsonl")
    download_resumable("https://example.invalid/Empresas0.zip", destination, 5, tracker, chunk_bytes=3)

    assert destination.read_bytes() == b"abcde"
    assert not destination.with_suffix(".zip.part").exists()
    assert tracker.stages[0]["bytes_done"] == 5


def test_collection_extracts_receita_members_without_csv_suffix_to_canonical_name(tmp_path):
    import zipfile
    from scripts.prospecto_collect import ProgressTracker, extract_archive

    archive_path = tmp_path / "Estabelecimentos2.zip"
    with zipfile.ZipFile(archive_path, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("K3241.K03200Y2.D61114.ESTABELE", "123;456\n")
    tracker = ProgressTracker(tmp_path / "status.json", tmp_path / "events.jsonl")

    extracted = extract_archive(archive_path, tmp_path / "csv", tracker)

    assert extracted == (tmp_path / "csv" / "Estabelecimentos2.csv",)
    assert extracted[0].read_text(encoding="utf-8") == "123;456\n"
