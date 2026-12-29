"""Jarvis AWS lab handlers (fatias 1-4 e 7 do plano de AWS pratica).

Codigo puro + boto3 apenas dentro das funcoes que falam com a AWS, para os
testes locais rodarem sem conta, sem rede e sem boto3 instalado: os clientes
sao injetaveis. Nenhum segredo aqui; configuracao vem de variaveis de
ambiente definidas no template SAM.
"""

from __future__ import annotations

import hashlib
import json
import os
import time
import uuid
from typing import Any, Callable

# ---------------------------------------------------------------- fatia 1


def health_handler(event: dict[str, Any] | None = None, context: Any = None) -> dict[str, Any]:
    """GET /health via Lambda Function URL. Espelho do /health do Render."""
    body = {
        "status": "ok",
        "service": "jarvis-aws-lab",
        "slice": "lambda-health",
        "ts": int(time.time()),
    }
    return {
        "statusCode": 200,
        "headers": {"content-type": "application/json"},
        "body": json.dumps(body),
    }


# ---------------------------------------------------------------- fatia 2
# Mini-ledger append-only de recibos em DynamoDB, mesmo desenho do ledger
# Supabase: grava uma vez, nunca atualiza, leitura por id.


def build_receipt(payload: dict[str, Any], *, receipt_id: str | None = None,
                  now: int | None = None) -> dict[str, Any]:
    canonical = json.dumps(payload, sort_keys=True, ensure_ascii=False)
    return {
        "receipt_id": receipt_id or str(uuid.uuid4()),
        "created_at": now if now is not None else int(time.time()),
        "payload": canonical,
        "payload_sha256": hashlib.sha256(canonical.encode("utf-8")).hexdigest(),
    }


def put_receipt(table: Any, payload: dict[str, Any], **kwargs: Any) -> dict[str, Any]:
    """Append-only: ConditionExpression recusa sobrescrever receipt_id."""
    receipt = build_receipt(payload, **kwargs)
    table.put_item(
        Item=receipt,
        ConditionExpression="attribute_not_exists(receipt_id)",
    )
    return receipt


def get_receipt(table: Any, receipt_id: str) -> dict[str, Any] | None:
    response = table.get_item(Key={"receipt_id": receipt_id})
    return response.get("Item")


def verify_receipt(receipt: dict[str, Any]) -> bool:
    digest = hashlib.sha256(receipt["payload"].encode("utf-8")).hexdigest()
    return digest == receipt["payload_sha256"]


def _receipts_table() -> Any:  # pragma: no cover - exige conta AWS
    import boto3

    return boto3.resource("dynamodb").Table(os.environ["RECEIPTS_TABLE"])


def ledger_handler(event: dict[str, Any], context: Any = None,
                   table: Any = None) -> dict[str, Any]:
    table = table if table is not None else _receipts_table()
    method = (event.get("requestContext", {}).get("http", {}) or {}).get("method", "POST")
    if method == "GET":
        receipt_id = (event.get("queryStringParameters") or {}).get("receipt_id", "")
        receipt = get_receipt(table, receipt_id)
        if receipt is None:
            return {"statusCode": 404, "body": json.dumps({"error": "not_found"})}
        return {"statusCode": 200, "body": json.dumps(receipt, default=str)}
    payload = json.loads(event.get("body") or "{}")
    receipt = put_receipt(table, payload)
    return {"statusCode": 201, "body": json.dumps(receipt, default=str)}


# ---------------------------------------------------------------- fatia 3
# Fila SQS + DLQ: registro envenenado falha sozinho (batchItemFailures),
# o resto do lote processa. EventBridge agenda o job de coleta.


def process_job(job: dict[str, Any]) -> dict[str, Any]:
    kind = job.get("kind")
    if kind == "collect_world_model":
        # Na conta real, busca USGS/NASA igual ao World Model do Render.
        return {"kind": kind, "sources": job.get("sources", ["usgs_earthquakes", "nasa_eonet"]),
                "status": "queued_for_collection"}
    if kind == "ping":
        return {"kind": kind, "status": "pong"}
    raise ValueError(f"unknown job kind: {kind!r}")


def worker_handler(event: dict[str, Any], context: Any = None,
                   process: Callable[[dict[str, Any]], dict[str, Any]] = process_job,
                   ) -> dict[str, Any]:
    failures = []
    for record in event.get("Records", []):
        try:
            process(json.loads(record["body"]))
        except Exception:
            # Falha parcial: so este registro volta para a fila e, apos
            # maxReceiveCount, cai na DLQ. Nao derruba o lote inteiro.
            failures.append({"itemIdentifier": record["messageId"]})
    return {"batchItemFailures": failures}


# ---------------------------------------------------------------- fatia 4


def render_status_page(snapshot: dict[str, Any]) -> str:
    """Pagina de status estatica para o bucket S3 privado (fatia 4)."""
    rows = "".join(
        f"<tr><td>{key}</td><td>{value}</td></tr>"
        for key, value in sorted(snapshot.items())
    )
    return (
        "<!doctype html><html lang=\"pt-BR\"><head><meta charset=\"utf-8\">"
        "<title>Jarvis — status</title></head><body>"
        f"<h1>Jarvis AWS lab</h1><table>{rows}</table>"
        "</body></html>"
    )


# ---------------------------------------------------------------- fatia 7
# Bedrock: extracao de fact-link (WM-FACT-LINKS) com custo por chamada.
# Desligado por padrao; so roda com BEDROCK_MODEL_ID definido no template.


def bedrock_extract(client: Any, model_id: str, text: str) -> dict[str, Any]:
    response = client.invoke_model(
        modelId=model_id,
        body=json.dumps({
            "anthropic_version": "bedrock-2023-05-31",
            "max_tokens": 512,
            "messages": [{
                "role": "user",
                "content": (
                    "Extraia afirmacoes factuais do texto como JSON "
                    f'[{{"claim": "...", "confidence": 0.0}}]:\n{text}'
                ),
            }],
        }),
    )
    payload = json.loads(response["body"].read())
    usage = payload.get("usage", {})
    return {"text": payload["content"][0]["text"], "usage": usage}
