"""Discover, download, verify, extract and ingest all official CNPJ partitions."""
from __future__ import annotations
import argparse, json, os, re, sys, time, urllib.parse, urllib.request, zipfile
import xml.etree.ElementTree as ET
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable

DEFAULT_BASE = "https://arquivos.receitafederal.gov.br/public.php/dav/files/YggdBLfdninEJX9"
AUXILIARY = ("Cnaes.zip", "Municipios.zip", "Naturezas.zip", "Qualificacoes.zip", "Paises.zip", "Motivos.zip", "Simples.zip")
PARTITION_RE = re.compile(r"^(Estabelecimentos|Empresas)(\d+)\.zip$", re.IGNORECASE)


def parse_propfind_manifest(payload: bytes) -> dict[str, int]:
    """Parse ZIP names and Content-Length values from a DAV multistatus."""
    root = ET.fromstring(payload)
    manifest = {}
    for response in root.iter():
        if response.tag.rsplit("}", 1)[-1] != "response":
            continue
        href = next((n.text for n in response.iter() if n.tag.rsplit("}", 1)[-1] == "href"), None)
        if not href:
            continue
        name = urllib.parse.unquote(href.rstrip("/").rsplit("/", 1)[-1])
        if not name.lower().endswith(".zip"):
            continue
        raw = next((n.text for n in response.iter() if n.tag.rsplit("}", 1)[-1] == "getcontentlength"), None)
        if raw is None or int(raw) <= 0:
            raise ValueError(f"Tamanho ausente/inválido no catálogo para {name}")
        manifest[name] = int(raw)
    if not manifest:
        raise ValueError("Catálogo DAV não retornou arquivos ZIP")
    return manifest


def validate_partition_sequence(manifest: dict[str, int], prefix: str) -> tuple[str, ...]:
    found = sorted((int(m.group(2)), name) for name in manifest if (m := PARTITION_RE.match(name)) and m.group(1).lower() == prefix.lower())
    if not found:
        raise ValueError(f"Catálogo sem partições {prefix}")
    indexes = [i for i, _ in found]
    missing = sorted(set(range(indexes[-1] + 1)) - set(indexes))
    if missing:
        raise ValueError(f"{prefix}: sequência de partições incompleta; faltam partições {missing}")
    return tuple(name for _, name in found)


class ProgressTracker:
    """Atomic status snapshot plus append-only events with monotonic durations."""
    def __init__(self, snapshot_path: Path, events_path: Path, *, clock: Callable[[], float] = time.monotonic):
        self.snapshot_path, self.events_path, self.clock = snapshot_path, events_path, clock
        snapshot_path.parent.mkdir(parents=True, exist_ok=True)
        events_path.parent.mkdir(parents=True, exist_ok=True)
        self.started_at = datetime.now(timezone.utc).isoformat()
        self.stages: list[dict] = []
        self.current: dict | None = None
        self.state = "running"
        self._write()

    def _write(self):
        current = ({k: v for k, v in self.current.items() if k != "started_monotonic"}
                   if self.current else None)
        payload = {"schema_version": 1, "state": self.state, "started_at": self.started_at,
                   "updated_at": datetime.now(timezone.utc).isoformat(), "current_stage": current,
                   "last_stage": self.stages[-1] if self.stages else None, "stages": self.stages[-100:]}
        temporary = self.snapshot_path.with_suffix(self.snapshot_path.suffix + ".tmp")
        temporary.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
        os.replace(temporary, self.snapshot_path)

    def _event(self, event: str, payload: dict):
        with self.events_path.open("a", encoding="utf-8") as handle:
            handle.write(json.dumps({"event": event, "at": datetime.now(timezone.utc).isoformat(), **payload}, ensure_ascii=False) + "\n")

    def start(self, stage: str, item: str, *, total_bytes: int | None = None):
        self.current = {"stage": stage, "item": item, "started_monotonic": self.clock(), "total_bytes": total_bytes, "bytes_done": 0}
        self._event("stage_started", {k: v for k, v in self.current.items() if k != "started_monotonic"})
        self._write()

    def update(self, *, bytes_done: int | None = None):
        if self.current is not None:
            if bytes_done is not None:
                self.current["bytes_done"] = bytes_done
            self._write()

    def finish(self, stage: str, item: str, *, bytes_done: int | None = None,
               status: str = "completed", metrics: dict | None = None):
        if self.current is None or (self.current["stage"], self.current["item"]) != (stage, item):
            raise RuntimeError("Tentativa de concluir uma etapa diferente da etapa ativa")
        ended = self.clock()
        record = {k: v for k, v in self.current.items() if k != "started_monotonic"}
        record.update(duration_seconds=round(max(0.0, ended - self.current["started_monotonic"]), 3), status=status)
        if bytes_done is not None:
            record["bytes_done"] = bytes_done
        if metrics:
            record.update(metrics)
        self.stages.append(record)
        self.current = None
        self._event("stage_completed", record)
        self._write()

    def fail(self, error: str):
        self.state = "failed"
        if self.current:
            self.current["error"] = error[:500]
        self._event("collection_failed", {"error": error[:500], "current_stage": self.current})
        self._write()

    def complete(self):
        self.state = "completed"
        self._write()


def _request(url: str, *, method="GET", headers=None, data=None, timeout=60):
    req = urllib.request.Request(url, data=data, headers=headers or {}, method=method)
    return urllib.request.urlopen(req, timeout=timeout)


def fetch_manifest(month_url: str) -> dict[str, int]:
    body = b'<?xml version="1.0"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/></d:prop></d:propfind>'
    with _request(month_url.rstrip("/") + "/", method="PROPFIND", headers={"Depth": "1", "Content-Type": "application/xml"}, data=body) as response:
        if response.status != 207:
            raise RuntimeError(f"Catálogo DAV respondeu HTTP {response.status}; esperado 207")
        return parse_propfind_manifest(response.read())


def download_resumable(url: str, destination: Path, total: int, tracker: ProgressTracker, *, chunk_bytes=32 * 1024 * 1024):
    destination.parent.mkdir(parents=True, exist_ok=True)
    partial = destination.with_suffix(destination.suffix + ".part")
    current = partial.stat().st_size if partial.exists() else 0
    if current > total:
        partial.unlink(); current = 0
    tracker.start("download", destination.name, total_bytes=total)
    tracker.update(bytes_done=current)
    with partial.open("ab") as output:
        while current < total:
            end = min(total - 1, current + chunk_bytes - 1)
            request = urllib.request.Request(url, headers={"Range": f"bytes={current}-{end}"})
            for attempt in range(3):
                try:
                    with urllib.request.urlopen(request, timeout=110) as response:
                        if response.status != 206:
                            raise RuntimeError(f"Servidor ignorou Range: HTTP {response.status}")
                        expected = end - current + 1
                        content_range = response.headers.get("Content-Range", "")
                        if not content_range.startswith(f"bytes {current}-{end}/{total}"):
                            raise RuntimeError(f"Content-Range inesperado: {content_range}")
                        chunk = response.read()
                        if len(chunk) != expected:
                            raise RuntimeError(f"Chunk incompleto: {len(chunk)} de {expected} bytes")
                        output.write(chunk); output.flush()
                        current = end + 1
                        tracker.update(bytes_done=current)
                    break
                except Exception:
                    if attempt == 2:
                        raise
    if partial.stat().st_size != total:
        raise RuntimeError(f"Arquivo incompleto: {partial.stat().st_size}/{total}")
    os.replace(partial, destination)
    tracker.finish("download", destination.name, bytes_done=total)


def extract_archive(archive_path: Path, csv_dir: Path, tracker: ProgressTracker) -> tuple[Path, ...]:
    # ZipExtFile validates the member CRC when it reaches EOF; doing a separate
    # testzip() pass would decompress every multi-GB member twice.
    extracted = []
    csv_dir.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(archive_path) as archive:
        # Receita Federal members use legacy suffixes such as .ESTABELE,
        # .EMPRECSV and .MUNICCSV, not the .csv extension. Each official ZIP
        # in this dataset contains one data member; normalize its output name
        # from the archive partition so the store builder can discover it.
        members = [member for member in archive.infolist() if not member.is_dir()]
        if len(members) != 1:
            raise ValueError(
                f"{archive_path.name}: esperado exatamente um arquivo de dados no ZIP; "
                f"encontrados {len(members)}"
            )
        total_bytes = sum(member.file_size for member in members)
        tracker.start("verify_extract", archive_path.name, total_bytes=total_bytes)
        bytes_done = 0
        for member in members:
            target = csv_dir / f"{archive_path.stem}.csv"
            temporary = target.with_suffix(target.suffix + ".part")
            with archive.open(member) as source, temporary.open("wb") as output:
                while chunk := source.read(8 * 1024 * 1024):
                    output.write(chunk)
                    bytes_done += len(chunk)
                    tracker.update(bytes_done=bytes_done)
            os.replace(temporary, target)
            extracted.append(target)
    tracker.finish("verify_extract", archive_path.name, bytes_done=bytes_done)
    return tuple(extracted)


def build_parser():
    parser = argparse.ArgumentParser(description="Coleta monitorada de todas as partições oficiais do CNPJ")
    parser.add_argument("--month", default=datetime.now().strftime("%Y-%m"))
    parser.add_argument("--data-root", type=Path, default=Path.home() / "JarvisData" / "prospecting")
    parser.add_argument("--db", type=Path)
    parser.add_argument("--uf", action="append", required=True)
    parser.add_argument("--base-url", default=DEFAULT_BASE)
    parser.add_argument("--chunk-mib", type=int, default=32)
    parser.add_argument("--memory-limit", default="1GB")
    parser.add_argument("--threads", type=int, default=2)
    return parser


def main(argv=None):
    args = build_parser().parse_args(argv)
    if not re.fullmatch(r"\d{4}-\d{2}", args.month):
        raise SystemExit("--month deve usar YYYY-MM")
    base = f"{args.base_url.rstrip('/')}/{args.month}"
    data_dir = args.data_root / args.month
    archives, csv_dir, logs = data_dir / "archives", data_dir / "csv", data_dir / "logs"
    tracker = ProgressTracker(logs / "collection-status.json", logs / "collection-events.jsonl")
    try:
        tracker.start("catalog", args.month)
        manifest = fetch_manifest(base)
        establishments = validate_partition_sequence(manifest, "Estabelecimentos")
        companies = validate_partition_sequence(manifest, "Empresas")
        selected = (*establishments, *companies, *(name for name in AUXILIARY if name in manifest))
        missing_aux = [name for name in AUXILIARY if name not in manifest]
        tracker.finish("catalog", args.month)
        for name in selected:
            archive = archives / name
            if archive.is_file() and archive.stat().st_size == manifest[name]:
                tracker.start("download", name, total_bytes=manifest[name])
                tracker.finish("download", name, bytes_done=manifest[name], status="already_present")
            else:
                download_resumable(f"{base}/{urllib.parse.quote(name)}", archive, manifest[name], tracker, chunk_bytes=max(1, args.chunk_mib) * 1024 * 1024)
            expected_csv = csv_dir / (name[:-4] + ".csv")
            if not expected_csv.is_file() or expected_csv.stat().st_size == 0:
                extract_archive(archive, csv_dir, tracker)
        from app.adapters.infrastructure.prospecting import CnpjStoreBuilder, CnpjStoreFiles

        db = args.db or data_dir / f"prospecto-{args.month}.duckdb"
        files = CnpjStoreFiles(
            establishments=tuple(sorted(csv_dir.glob("Estabelecimentos*.csv"))),
            companies=tuple(sorted(csv_dir.glob("Empresas*.csv"))),
            municipalities=csv_dir / "Municipios.csv",
            cnaes=csv_dir / "Cnaes.csv",
            simples=(csv_dir / "Simples.csv") if (csv_dir / "Simples.csv").is_file() else None,
            legal_natures=(csv_dir / "Naturezas.csv") if (csv_dir / "Naturezas.csv").is_file() else None,
            qualifications=(csv_dir / "Qualificacoes.csv") if (csv_dir / "Qualificacoes.csv").is_file() else None,
            countries=(csv_dir / "Paises.csv") if (csv_dir / "Paises.csv").is_file() else None,
            situation_reasons=(csv_dir / "Motivos.csv") if (csv_dir / "Motivos.csv").is_file() else None,
        )
        missing = files.missing()
        if missing:
            raise FileNotFoundError("CSV extraídos ausentes: " + ", ".join(missing))

        def report_ingest_progress(event: str, stage: str, item: str, details: dict) -> None:
            if event == "started":
                tracker.start(stage, item)
            elif event == "completed":
                tracker.finish(stage, item, metrics=details)

        report = CnpjStoreBuilder(
            db,
            scope_ufs=tuple(args.uf),
            memory_limit=args.memory_limit,
            threads=args.threads,
            progress_callback=report_ingest_progress,
        ).build(files)
        tracker.complete()
        print(f"store: {report.database}")
        print(f"estabelecimentos materializados: {report.establishment_rows}; empresas: {report.company_rows}")
        print(f"arquivos carregados agora: {len(report.ingested_files)}; reutilizados: {len(report.skipped_files)}")
        print(f"coleta concluída; partições: {len(establishments)} estabelecimentos, {len(companies)} empresas; auxiliares ausentes: {', '.join(missing_aux) or 'nenhum'}")
        print(f"telemetria: {logs / 'collection-status.json'}")
        return 0
    except Exception as exc:
        tracker.fail(f"{type(exc).__name__}: {exc}")
        print(f"erro na coleta: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
