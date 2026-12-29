"""Testes locais do lab AWS: provam o que da sem conta, rede ou boto3."""

from __future__ import annotations

import importlib.util
import json
import pathlib
import sys

import pytest
import yaml

ROOT = pathlib.Path(__file__).resolve().parents[2]
HANDLERS = ROOT / "deploy" / "aws" / "src" / "handlers.py"
TEMPLATE = ROOT / "deploy" / "aws" / "template.yaml"
WORKFLOW = ROOT / ".github" / "workflows" / "aws-lab-deploy.yml"
if not WORKFLOW.exists():
    # O conector GitHub nao tem permissao de workflows; o arquivo vive em
    # deploy/aws/ ate ser movido pela rota Termux (ver README do lab).
    WORKFLOW = ROOT / "deploy" / "aws" / "github-workflow-aws-lab-deploy.yml"


def _load_handlers():
    spec = importlib.util.spec_from_file_location("aws_lab_handlers", HANDLERS)
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


handlers = _load_handlers()


class FakeTable:
    """DynamoDB minimo: honra a condicao append-only como o servico real."""

    def __init__(self):
        self.items = {}

    def put_item(self, Item, ConditionExpression=None):
        if "attribute_not_exists" in (ConditionExpression or ""):
            if Item["receipt_id"] in self.items:
                raise RuntimeError("ConditionalCheckFailedException")
        self.items[Item["receipt_id"]] = Item

    def get_item(self, Key):
        item = self.items.get(Key["receipt_id"])
        return {"Item": item} if item else {}


# ------------------------------------------------------------------ fatia 1
def test_health_ok():
    response = handlers.health_handler()
    assert response["statusCode"] == 200
    assert json.loads(response["body"])["status"] == "ok"


# ------------------------------------------------------------------ fatia 2
def test_receipt_append_only_and_hash():
    table = FakeTable()
    receipt = handlers.put_receipt(table, {"event": "merge", "pr": 996},
                                   receipt_id="r1", now=1)
    assert handlers.verify_receipt(receipt)
    assert handlers.get_receipt(table, "r1")["payload_sha256"] == receipt["payload_sha256"]
    with pytest.raises(RuntimeError):
        handlers.put_receipt(table, {"event": "overwrite"}, receipt_id="r1", now=2)


def test_ledger_handler_post_then_get_and_404():
    table = FakeTable()
    created = handlers.ledger_handler({"body": '{"a": 1}'}, table=table)
    assert created["statusCode"] == 201
    receipt_id = json.loads(created["body"])["receipt_id"]
    got = handlers.ledger_handler(
        {"requestContext": {"http": {"method": "GET"}},
         "queryStringParameters": {"receipt_id": receipt_id}}, table=table)
    assert got["statusCode"] == 200
    missing = handlers.ledger_handler(
        {"requestContext": {"http": {"method": "GET"}},
         "queryStringParameters": {"receipt_id": "nope"}}, table=table)
    assert missing["statusCode"] == 404


# ------------------------------------------------------------------ fatia 3
def test_worker_poison_record_fails_alone():
    event = {"Records": [
        {"messageId": "ok-1", "body": '{"kind": "ping"}'},
        {"messageId": "poison", "body": '{"kind": "explode"}'},
        {"messageId": "ok-2", "body": '{"kind": "collect_world_model"}'},
    ]}
    result = handlers.worker_handler(event)
    assert result["batchItemFailures"] == [{"itemIdentifier": "poison"}]


# ------------------------------------------------------------------ fatia 4
def test_status_page_renders_snapshot():
    page = handlers.render_status_page({"health": "ok"})
    assert "Jarvis AWS lab" in page and "ok" in page


# ------------------------------------------------------------------ fatia 7
def test_bedrock_extract_parses_usage():
    class FakeBody:
        def read(self):
            return json.dumps({
                "content": [{"text": "[]"}],
                "usage": {"input_tokens": 10, "output_tokens": 2},
            }).encode()

    class FakeClient:
        def invoke_model(self, modelId, body):
            assert modelId == "model-x"
            return {"body": FakeBody()}

    result = handlers.bedrock_extract(FakeClient(), "model-x", "texto")
    assert result["usage"]["input_tokens"] == 10


# ------------------------------------------------------- template e workflow
class _CfnLoader(yaml.SafeLoader):
    pass


def _unknown_tag(loader, tag_suffix, node):
    if isinstance(node, yaml.ScalarNode):
        return loader.construct_scalar(node)
    if isinstance(node, yaml.SequenceNode):
        return loader.construct_sequence(node)
    return loader.construct_mapping(node)


_CfnLoader.add_multi_constructor("!", _unknown_tag)


@pytest.fixture(scope="module")
def template():
    return yaml.load(TEMPLATE.read_text(encoding="utf-8"), Loader=_CfnLoader)


def test_template_guardrails(template):
    resources = template["Resources"]
    # Fatia 0: orcamento existe.
    assert resources["LabBudget"]["Type"] == "AWS::Budgets::Budget"
    # Fatias que cobram parado nascem desligadas por condicao.
    assert template["Parameters"]["EnableRds"]["Default"] == "false"
    assert template["Parameters"]["EnableEc2"]["Default"] == "false"
    assert resources["LabDb"]["Condition"] == "RdsOn"
    assert resources["LabEc2"]["Condition"] == "Ec2On"
    # Agendamento nasce desligado.
    assert resources["CollectionSchedule"]["Properties"]["State"] == "DISABLED"
    # Nada que queime credito parado.
    types = {r["Type"] for r in resources.values()}
    assert "AWS::EC2::NatGateway" not in types
    assert not any("LoadBalancer" in t for t in types)


def test_template_least_privilege(template):
    resources = template["Resources"]
    # Ledger: so Put/Get, nunca Update/Delete; URL exige IAM.
    ledger = resources["LedgerFunction"]["Properties"]
    assert ledger["FunctionUrlConfig"]["AuthType"] == "AWS_IAM"
    actions = ledger["Policies"][0]["Statement"][0]["Action"]
    assert set(actions) == {"dynamodb:PutItem", "dynamodb:GetItem"}
    # S3 privado de verdade.
    block = resources["StatusBucket"]["Properties"]["PublicAccessBlockConfiguration"]
    assert all(block.values())
    # RDS/EC2 sem exposicao publica.
    assert resources["LabDb"]["Properties"]["PubliclyAccessible"] is False
    assert resources["LabEc2SecurityGroup"]["Properties"]["SecurityGroupIngress"] == []
    # OIDC preso a main deste repositorio.
    role = resources["GitHubDeployRole"]["Properties"]["AssumeRolePolicyDocument"]
    condition = role["Statement"][0]["Condition"]
    assert "refs/heads/main" in str(condition["StringLike"])


def test_no_secrets_versioned():
    for path in [TEMPLATE, WORKFLOW, HANDLERS]:
        text = path.read_text(encoding="utf-8")
        assert "AK" + "IA" not in text
        assert "aws_secret_access_key" not in text.lower()


def test_workflow_inert_without_variable():
    text = WORKFLOW.read_text(encoding="utf-8")
    assert "workflow_dispatch" in text
    assert "vars.AWS_LAB_ENABLED == 'true'" in text
    assert "id-token: write" in text
