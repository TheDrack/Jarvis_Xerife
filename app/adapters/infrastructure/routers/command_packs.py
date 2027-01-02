# -*- coding: utf-8 -*-
"""Pack de comandos ativo: GET /v1/command-packs/{pack_id}.

Leitura pública do pack ativo (dado declarativo validado, sem
segredo, sem power na allowlist); escrita continua só do dono via
service_role direto no Supabase. Cliente valida esquema+hash e
mantém cache offline/fallback embutido.
"""
from fastapi import APIRouter
from fastapi.responses import JSONResponse

from app.communication.command_packs import payload_sha256, validate_pack


def create_command_packs_router() -> APIRouter:
    router = APIRouter(tags=["command-packs"])

    @router.get("/v1/command-packs/{pack_id}")
    async def get_active_pack(pack_id: str):
        from app.adapters.infrastructure.supabase_client import (
            get_supabase_admin_client,
        )

        client = get_supabase_admin_client()
        if client is None:
            return JSONResponse(
                {"error": "command_packs_unavailable"}, status_code=503
            )
        active = (
            client.table("jarvis_command_pack_active")
            .select("active_version")
            .eq("pack_id", pack_id)
            .limit(1)
            .execute()
        )
        if not active.data:
            return JSONResponse({"error": "pack_not_found"}, status_code=404)
        version = active.data[0]["active_version"]
        rows = (
            client.table("jarvis_command_packs")
            .select("version,payload,payload_sha256")
            .eq("pack_id", pack_id)
            .eq("version", version)
            .limit(1)
            .execute()
        )
        if not rows.data:
            return JSONResponse({"error": "pack_not_found"}, status_code=404)
        row = rows.data[0]
        payload = row["payload"]
        if validate_pack(payload) or payload_sha256(payload) != row["payload_sha256"]:
            return JSONResponse({"error": "pack_invalid"}, status_code=500)
        return {
            "pack_id": pack_id,
            "version": row["version"],
            "payload": payload,
            "payload_sha256": row["payload_sha256"],
        }

    return router
