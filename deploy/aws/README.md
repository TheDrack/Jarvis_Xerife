# Jarvis AWS lab — plano de AWS prática

Laboratório para transformar o que o Comandante já opera (Render, Supabase,
FastAPI em produção) em experiência AWS declarável e honesta. Código e IaC
prontos antes da conta; com a conta criada, deploy é um passo.

## Regras duras

- Só plano gratuito da AWS (crédito de inscrição/atividades; ao acabar, a
  conta fecha em vez de cobrar). Nunca migrar para pago sem sim explícito.
- Região `us-east-1`. Proibido NAT Gateway, ALB, Route 53 e Aurora.
- RDS e EC2 nascem desligados no template (`EnableRds`/`EnableEc2=false`):
  ligar, provar e desligar no mesmo dia.
- Nenhum segredo no repositório. Senha do RDS é gerenciada pelo Secrets
  Manager; deploy é por OIDC, sem chave longa.
- Dado operacional continua no Supabase; aqui é só laboratório.

## Fatias

| # | Fatia | No template/código | Prova na conta |
|---|-------|--------------------|----------------|
| 0 | Guardrails | `LabBudget` (alertas US$ 5 e US$ 20) + MFA manual | alerta configurado |
| 1 | Lambda health | `HealthFunction` + Function URL + log 7d | URL 200 + log |
| 2 | DynamoDB + IAM | `ReceiptsTable`, `LedgerFunction` só Put/Get | escrita/leitura + acesso negado |
| 3 | SQS + EventBridge | `JobsQueue`/`JobsDlq`, schedule desligado | mensagem ok + veneno na DLQ |
| 4 | S3 | `StatusBucket` privado, `render_status_page` | página no ar, bucket fechado |
| 5 | RDS | `LabDb` condicionado, `sql/001_ledger.sql` | migration + consulta, apagar no dia |
| 6 | EC2 | `LabEc2` condicionado, sem ingress, IMDSv2 | API responde, instância terminada |
| 7 | Bedrock | policy condicionada a `BedrockModelId`, `bedrock_extract` | resposta + custo medido |
| 8 | OIDC | `GitHubOidcProvider`, `GitHubDeployRole` (só `main`) | push/dispatch virando deploy |

## O que já está provado sem conta

`tests/deploy/test_aws_lab.py`: handlers com clientes falsos (append-only
com hash, falha parcial de lote SQS, health, status, Bedrock) e contrato
do template (guardrails, IAM mínimo, S3 privado, OIDC preso à `main`,
workflow inerte sem variável).

## Passo do Comandante (conta) e deploy em um passo

1. Criar a conta no plano gratuito e ativar MFA na raiz. Se pedir cartão,
   parar e avisar. Nunca passar senha/chave no chat.
2. Primeiro deploy local guiado (cria também a role OIDC da fatia 8):
   `sam build && sam deploy --guided` em `deploy/aws/`, informando
   `BudgetAlertEmail`.
3. No GitHub, variáveis do repositório: `AWS_LAB_ENABLED=true`,
   `AWS_LAB_ROLE_ARN` (output da stack) e `AWS_LAB_BUDGET_EMAIL`.
   Daí em diante, deploy é o workflow manual `aws-lab-deploy` — o arquivo
   nasce em `deploy/aws/github-workflow-aws-lab-deploy.yml` porque o
   conector GitHub não tem permissão de workflows; mover para
   `.github/workflows/aws-lab-deploy.yml` pela rota Termux.

Teardown: `sam delete --stack-name jarvis-aws-lab` apaga tudo do lab.

## Declaração honesta

Hoje: nenhuma experiência AWS. Após as fatias 1–4 provadas na conta:
"experiência prática em projeto próprio com Lambda, DynamoDB, SQS, S3,
IAM e CloudWatch" — formulário: menos de 2 anos. 2–4 anos só com tempo
real de responsabilidade em produção.
