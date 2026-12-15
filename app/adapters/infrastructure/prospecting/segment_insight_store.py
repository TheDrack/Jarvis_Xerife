"""Segment aggregates from the materialized CNPJ DuckDB store.

Computes the ``SegmentInsight`` behind the value-first template directly
from the Receita Federal open-data extract (``establishments`` joined to
``municipalities``), read-only, mirroring ``CnpjStoreProvider``. Active
means ``situacao_cadastral = '02'``; "opened recently" uses
``data_inicio_atividade``. No personal data leaves this query — only two
counts and their provenance.
"""

from __future__ import annotations

from datetime import date
from pathlib import Path
from typing import Iterable, Optional

from app.application.prospecting.value_first import SegmentInsight
from app.domain.prospecting.icp import normalize_text


class DuckDbSegmentInsightProvider:
    """Callable provider: segment definition in, sourced insight out."""

    def __init__(self, database: Path | str, *, competence: str) -> None:
        self._database = Path(database)
        self._competence = competence

    def insight(
        self,
        *,
        segment_label: str,
        region_label: str,
        cnae_prefixes: Iterable[str],
        cities: Iterable[str],
        state: str = "SC",
        recent_since: date,
    ) -> Optional[SegmentInsight]:
        prefixes = [p.strip() for p in cnae_prefixes if p and p.strip()]
        wanted = {normalize_text(c) for c in cities if c and c.strip()}
        if not prefixes or not wanted:
            return None
        import duckdb

        if not self._database.is_file():
            raise FileNotFoundError(f"prospecting store not found: {self._database}")
        connection = duckdb.connect(str(self._database), read_only=True)
        try:
            codes = sorted(
                {
                    row[0]
                    for row in connection.execute(
                        "SELECT codigo, nome FROM municipalities"
                    ).fetchall()
                    if normalize_text(row[1] or "") in wanted
                }
            )
            if not codes:
                return None
            prefix_clause = " OR ".join(
                "substr(e.cnae_principal, 1, ?) = ?" for _ in prefixes
            )
            params: list[object] = []
            for prefix in prefixes:
                params.extend([len(prefix), prefix])
            row = connection.execute(
                "SELECT count(*), "
                "sum(CASE WHEN e.data_inicio_atividade >= ? THEN 1 ELSE 0 END) "
                "FROM establishments e "
                f"WHERE e.uf = ? AND e.situacao_cadastral = '02' "
                f"AND e.municipio IN ({', '.join('?' for _ in codes)}) "
                f"AND ({prefix_clause})",
                [recent_since.strftime("%Y%m%d"), state, *codes, *params],
            ).fetchone()
        finally:
            connection.close()
        if not row or not row[0]:
            return None
        return SegmentInsight(
            segment_label=segment_label,
            region_label=region_label,
            active_total=int(row[0]),
            opened_recent=int(row[1] or 0),
            recent_since=recent_since,
            source_ref=(
                f"receita_cnpj_duckdb competencia {self._competence} "
                f"uf={state} cnae_prefixos={','.join(prefixes)}"
            ),
        )


__all__ = ["DuckDbSegmentInsightProvider"]
