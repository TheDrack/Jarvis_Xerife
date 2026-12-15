"""Adapter Nexus da ferramenta própria de documentos do Prospecto.

Expõe a geração de documentos (``documents.py``, só stdlib) como
operações do Tool Registry, atrás do ToolDispatcher e do gateway
fail-closed: manifest não é grant, e sem ``granted_tools`` a chamada
é negada antes de qualquer arquivo ser escrito.

Contenção: os arquivos só são escritos dentro do diretório de saída
configurado pelo operador (``JARVIS_PROSPECTO_DOCUMENTS_DIR`` ou
``~/JarvisData/prospecto/documents``), com nome sanitizado vindo de
um slug validado — nunca caminho livre vindo do input. Dados reais
de lead entram por parâmetro e o arquivo gerado fica fora do repo.
"""

from __future__ import annotations

import hashlib
import os
import re
from pathlib import Path
from typing import Any, Optional

from app.adapters.infrastructure.prospecting.documents import (
    OfferPricing,
    normalize_leads,
    render_offer_pdf,
    render_sample_csv,
    render_sample_pdf,
    render_sample_xlsx,
)
from app.core.nexuscomponent import NexusComponent

_OUTPUT_ENV = "JARVIS_PROSPECTO_DOCUMENTS_DIR"
_SLUG_PATTERN = re.compile(r"^[a-z0-9][a-z0-9-]{0,60}$")


class ProspectingDocumentsAdapter(NexusComponent):
    """Geração local e determinística de documentos comerciais."""

    adapter_id = "prospecting_documents_adapter"

    def __init__(self, output_dir: Path | str | None = None) -> None:
        configured = output_dir if output_dir is not None else os.getenv(_OUTPUT_ENV)
        if configured is None or not str(configured).strip():
            self._output_dir = Path.home() / "JarvisData" / "prospecto" / "documents"
        else:
            self._output_dir = Path(configured).expanduser()

    @property
    def output_dir(self) -> Path:
        return self._output_dir

    def can_execute(self, context: Optional[dict[str, Any]] = None) -> bool:
        return True  # stdlib apenas; diretório é criado na escrita

    def execute(self, context: Optional[dict[str, Any]] = None) -> dict[str, Any]:
        return {
            "success": True,
            "adapter_id": self.adapter_id,
            "execution_mode": "active_bounded",
            "capabilities": ["prospecting.documents.generate"],
            "operations": [
                "generate_sample_pdf",
                "generate_sample_spreadsheet",
                "generate_offer_pdf",
            ],
        }

    def _write(self, slug: str, extension: str, content: bytes) -> dict[str, Any]:
        if not _SLUG_PATTERN.fullmatch(slug or ""):
            raise ValueError("slug invalido: use [a-z0-9-], ate 61 caracteres")
        self._output_dir.mkdir(parents=True, exist_ok=True)
        target = (self._output_dir / f"{slug}.{extension}").resolve()
        if self._output_dir.resolve() not in target.parents:
            raise ValueError("destino fora do diretorio de saida")
        target.write_bytes(content)
        return {
            "success": True,
            "path": str(target),
            "bytes": len(content),
            "sha256": hashlib.sha256(content).hexdigest(),
            "format": extension,
        }

    def generate_sample_pdf(
        self,
        leads: list[dict[str, Any]],
        generated_on: str,
        segment: str = "",
        city: str = "",
        slug: str = "amostra-prospecto",
    ) -> dict[str, Any]:
        rows = normalize_leads(leads)
        content = render_sample_pdf(
            rows, segment=segment, city=city, generated_on=generated_on
        )
        result = self._write(slug, "pdf", content)
        result["leads"] = len(rows)
        return result

    def generate_sample_spreadsheet(
        self,
        leads: list[dict[str, Any]],
        slug: str = "amostra-prospecto",
        format: str = "xlsx",
    ) -> dict[str, Any]:
        rows = normalize_leads(leads)
        if format == "xlsx":
            content = render_sample_xlsx(rows)
        elif format == "csv":
            content = render_sample_csv(rows)
        else:
            raise ValueError("format deve ser 'xlsx' ou 'csv'")
        result = self._write(slug, format, content)
        result["leads"] = len(rows)
        return result

    def generate_offer_pdf(
        self,
        generated_on: str,
        client_name: str = "",
        segment: str = "",
        city: str = "",
        pricing: dict[str, Any] | None = None,
        validity_days: int = 7,
        slug: str = "proposta-prospecto",
    ) -> dict[str, Any]:
        content = render_offer_pdf(
            client_name=client_name,
            segment=segment,
            city=city,
            generated_on=generated_on,
            pricing=OfferPricing.from_mapping(pricing),
            validity_days=validity_days,
        )
        return self._write(slug, "pdf", content)


__all__ = ["ProspectingDocumentsAdapter"]
