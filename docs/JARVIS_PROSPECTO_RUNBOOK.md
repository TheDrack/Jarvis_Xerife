# Runbook — buscar clientes de forma repetível

**Objetivo:** transformar "quem pode comprar" numa execução mensal de um comando, com o mesmo recorte de mercado, comparável entre meses.
**Escala:** a base oficial tem ~70 milhões de estabelecimentos; a forma saudável de consumi-la está em [JARVIS_PROSPECTO_DATA_PIPELINE.md](JARVIS_PROSPECTO_DATA_PIPELINE.md).
**Custo:** R$ 0 em dados (dados abertos da Receita, CC-BY).
**Estado:** em 17/11/2026 (UTC: 18/11), coleta integral das partições oficiais concluída e materialização DuckDB validada para `SC`: 3.639.756 estabelecimentos, 3.493.669 empresas e 2.592.381 vínculos Simples/MEI. Os CSVs de origem cobrem todas as partições nacionais; o banco materializado contém somente a UF solicitada.

## 1. O que é uma campanha

Um arquivo JSON em `config/prospecting/campaigns/` que congela duas coisas:

- **`query`** — o recorte de mercado: UF, municípios, prefixos de CNAE, só empresas ativas, limite.
- **`icp`** — o perfil de comprador: cidades/estados, setores, pesos por critério e o `fit_threshold`.

Campanhas são versionadas no Git: mudar o ICP é um diff revisável, não uma preferência escondida numa sessão de chat.

Campanha inicial da operação própria: `config/prospecting/campaigns/jarvis-prospecto-grande-florianopolis.json`.

## 2. Baixar a base automaticamente (todas as partições)

A coleta padrão agora deve usar `scripts/prospecto_collect.py`. O coletor consulta o catálogo DAV oficial via `PROPFIND`, lê os tamanhos publicados, descobre todas as partições `EstabelecimentosN.zip` e `EmpresasN.zip`, valida que as sequências começam em zero e não têm lacunas, baixa os arquivos em blocos HTTP Range retomáveis, verifica cada ZIP e extrai os CSVs. Também inclui os dicionários e o arquivo Simples/MEI quando publicados.

Não fixe a partição `1` nem copie listas de arquivos entre competências. O catálogo do mês é a fonte de verdade; partições ausentes interrompem o processo antes da ingestão. `SociosN.zip` não é baixado porque o store atual não o utiliza.

**Termux + Debian proot (Python/DuckDB):**

```bash
cd "$HOME/Jarvis_Xerife_repo"
proot-distro login debian -- bash -lc '
  cd /data/data/com.termux/files/home/Jarvis_Xerife_repo
  V=/data/data/com.termux/files/home/.venvs/jarvis-prospecto/bin/python
  PYTHONPATH="$PWD" "$V" -m scripts.prospecto_collect \
    --month 2026-11 \
    --data-root /data/data/com.termux/files/home/JarvisData/prospecting \
    --uf SC
'
```

O download é retomável por arquivo: blocos já gravados e validados não são baixados novamente. ZIPs completos e CSVs já extraídos também são reutilizados. A carga DuckDB recebe todos os CSVs encontrados; por padrão, materializa somente as UFs solicitadas, não uma cópia nacional.

A retomada da carga respeita a dependência entre tabelas: se novas partições de estabelecimentos forem materializadas, a tabela `companies` e os marcadores `EmpresasN.csv` são invalidados e reconstruídos. Isso é necessário porque os registros de empresas são filtrados pelos CNPJs presentes nos estabelecimentos; reutilizar a tabela antiga poderia deixar empresas de partições recém-adicionadas ausentes.

O DuckDB pode rejeitar bytes C1 não definidos no Windows-1252 encontrados em campos livres dos CSVs Latin-1. Nesse caso, o adaptador cria uma cópia temporária em streaming, substitui apenas `0x81`, `0x8D`, `0x8F`, `0x90` e `0x9D` por `?`, ingere a cópia e a remove. Os CSVs originais permanecem intactos e a quantidade de substituições é registrada em `collection-events.jsonl`.

O comando direto `prospecto_ingest.py` continua disponível, mas agora rejeita sequências incompletas quando descobre os arquivos automaticamente. A passagem explícita de `--establishments`/`--companies` continua sendo uma seleção deliberada de arquivos e não equivale à coleta integral.

## 3. Rodar

Para uso recorrente, carregue a base uma vez num store colunar (DuckDB) e consulte o store — metodologia, medições e limites em [JARVIS_PROSPECTO_DATA_PIPELINE.md](JARVIS_PROSPECTO_DATA_PIPELINE.md):

```bash
python scripts/prospecto_ingest.py --data-dir /dados/receita/2026-11 --db /dados/receita/prospecto-2026-11.duckdb --uf SC
python scripts/prospecto_run.py \
  --campaign config/prospecting/campaigns/jarvis-prospecto-grande-florianopolis.json \
  --store /dados/receita/prospecto-2026-11.duckdb \
  --out artifacts/prospecto
```

Para escolher o recorte na hora, sem editar JSON, use o catálogo de filtros:

```bash
python scripts/prospecto_run.py --list-presets
python scripts/prospecto_run.py \
  --campaign config/prospecting/campaigns/jarvis-prospecto-grande-florianopolis.json \
  --store /dados/receita/prospecto-2026-11.duckdb \
  --preset metalmecanica-sc \
  --out artifacts/prospecto
```

`limit` é o tamanho da página; a execução percorre todas as páginas até esgotar o filtro. `--max-companies` existe como teto de segurança e, quando corta, o manifesto marca `truncated`.

Para incluir leads que não estão no cadastro (indicação, site, inbound), aponte o CSV:

```bash
python scripts/prospecto_run.py --campaign ... --store ... \
  --external-leads leads/indicacoes.csv \
  --external-source-url https://exemplo.com/indicacoes \
  --out artifacts/prospecto
```

Colunas: `empresa` (obrigatória), `cnpj`, `cidade`, `uf`, `setor`, `site`, `fonte`, `fonte_url`. A entrega traz `cadastro_receita` com `encontrado`, `nao encontrado` ou `nao verificado` — leia essa coluna antes de prometer cobertura.

Sem store, a varredura direta nos CSVs continua válida para uma execução isolada:

```bash
python scripts/prospecto_run.py \
  --campaign config/prospecting/campaigns/jarvis-prospecto-grande-florianopolis.json \
  --data-dir /dados/receita/2026-11 \
  --out artifacts/prospecto
```

Ajustes úteis: `--limit 50` (amostra rápida), `--include-unqualified` (ver também quem ficou fora do ICP), `--now 2026-11-17T00:00:00+00:00` (execução reproduzível), `--establishments`/`--companies`/`--municipalities`/`--cnaes` (caminhos fora do padrão).


## 3a. Telemetria e monitor da coleta

Cada execução grava:

- `logs/collection-status.json`: snapshot atômico do estado atual, etapa em execução, bytes, últimas etapas e duração em segundos.
- `logs/collection-events.jsonl`: eventos append-only para auditoria e reconstrução da execução.

O coletor mede separadamente catálogo, download de cada ZIP, verificação CRC durante a extração de cada ZIP e ingestão de cada partição de estabelecimentos/empresas e de cada tabela auxiliar no DuckDB. O relógio usado para durações é monotônico; timestamps UTC são registrados à parte. Arquivos reaproveitados aparecem como `already_present`, sem serem confundidos com download novo.

A janela **Prospecto** do HUD Global inclui o monitor de ingestão, atualiza a cada cinco segundos enquanto estiver aberta e mostra estado, etapa atual, progresso de download, etapas concluídas e duração da última etapa. A rota `GET /api/prospecting/collection-status` exige o mesmo token local de sessão usado pela pesquisa. Se o servidor e o coletor estiverem em hosts diferentes, configure `JARVIS_PROSPECTO_STATUS` no servidor para apontar para uma cópia sincronizada do snapshot; a rota não abre acesso arbitrário ao filesystem.

Exemplo para apontar o HUD ao snapshot:

```bash
export JARVIS_PROSPECTO_STATUS="$HOME/JarvisData/prospecting/2026-11/logs/collection-status.json"
```

A interface é somente de acompanhamento nesta etapa; iniciar/parar uma coleta continua sendo uma ação explícita no terminal. Nenhum download de vários gigabytes começa apenas por abrir o HUD. Se a coleta for supervisionada por runit, inicie uma execução única com `sv once <serviço>`; `sv up` mantém o serviço em modo contínuo e pode reiniciar o coletor após a conclusão.

## 4. Ler a saída

Dois arquivos, com carimbo de tempo e sem sobrescrever execução anterior:

- `<campanha>-<AAAAmmddTHHMMSSZ>.csv` — o banco entregue ao cliente.
- `<campanha>-<AAAAmmddTHHMMSSZ>.json` — o manifesto da execução.

Manifesto responde "o que exatamente rodou": `query`, `profile_id`, `source_id`, `generated_at`, `scanned_rows`, `matched_rows`, `discovered_companies`, `delivered_rows`, `excluded_not_fit`, `needs_verification`, `truncated` e as notas da fonte. É a peça que torna a busca auditável e repetível.

Colunas do CSV: `empresa`, `cnpj`, `cidade`, `uf`, `setor`, `segmento`, `site`, `score_fit`, `intencao`, `confianca`, `classificacao`, `verificar`, critérios atendidos/não atendidos/sem dado e `fontes`.

A terceira peça é o histórico: `<out>/history/<campanha>-<stamp>.json`, com as empresas daquela entrega, usado para o diff do mês seguinte.

- `classificacao=outbound` — aderente ao ICP, sem sinal explícito de intenção: lista fria.
- `classificacao=priority` — aderente e com sinal explícito datado.
- `verificar=sim` — algum critério ficou sem dado (por exemplo porte) ou a confiança das evidências está abaixo do mínimo.

## 5. Repetir todo mês

1. Baixe a nova competência.
2. Rode a **mesma** campanha apontando para a nova pasta.
3. Leia o diff que o comando imprime: `entraram`, `sairam`, `mudaram` e `permaneceram`, com nome e CNPJ de cada empresa.
4. Compare também os manifestos: `discovered_companies`, `truncated` e `needs_verification`.

### Como o histórico funciona

Cada execução grava um snapshot das empresas efetivamente entregues em `<out>/history/<campanha>-<stamp>.json` (uma empresa por CNPJ; sem CNPJ, nome normalizado + cidade). No mês seguinte, o comando carrega o snapshot mais recente **pela data de referência gravada no arquivo**, não pela ordem do nome, calcula o diff e só então grava o novo. A mesma data de referência não pode ser gravada duas vezes: o comando falha em vez de sobrescrever histórico.

O diff responde o que os contadores não respondem: uma empresa que saiu do CSV fechou, mudou de atividade ou caiu fora do novo recorte — e é isso que precisa ser olhado antes de repetir a abordagem.

A seção `mudaram` (`~`) cobre quem continua na entrega mas piorou ou melhorou: queda de score por mudança de CNAE, ou passagem de `outbound` para `priority` quando aparece um sinal explícito. A transição vem escrita (`fit 100 -> 60, outbound -> not_fit`), sem exigir que se abra dois arquivos para descobrir o que aconteceu. Empresas que caem de tier e saem da entrega aparecem como `sairam` no modo padrão; para vê-las como `mudaram`, rode com `--include-unqualified`.

Use `--history <dir>` para guardar os snapshots fora da pasta de saída ou `--no-history` para uma execução exploratória.

Se `truncated=true`, o limite da consulta cortou a lista: aumente `limit` ou estreite CNAEs/municípios.

## 5b. Primeira execução real (17/11/2026, competência 2026-11)

Recorte: divisão 1 dos estabelecimentos (67.252 linhas, ~1% da divisão, que é ~10% da base nacional) + `Empresas1`, `Municipios`, `Cnaes` oficiais.

| Medida | Resultado |
|---|---|
| Estabelecimentos lidos | 67.252 |
| Ativos no recorte | 9.882 (14,7%) |
| Nas 4 cidades, qualquer CNAE | 428 |
| Nas 4 cidades com CNAE do recorte | 49 |
| Casados pelo adaptador (ativos) | 12 |
| Empresas úteis | 10 |
| Entregues no CSV | 7 |
| Fora do ICP | 3 (CNAE 461x — representantes comerciais não casam com os alvos de setor) |

Conclusões que mudaram a campanha:

- **Só 14,7% dos registros estão ativos.** `only_active` não é opcional; sem ele a lista seria majoritariamente de empresas baixadas.
- **O volume é estrutural, não pontual.** 12/67.252 = 0,018% da base. Extrapolando 70 milhões de estabelecimentos, o recorte atual tem ordem de **12 mil empresas ativas** — muito acima do limite. Logo o CSV é sempre uma amostra, e a amostra segue a ordem do arquivo (CNPJ base ascendente), não uma prioridade comercial. Por isso o limite da campanha caiu de 300 para 100 nesta rodada, e o manifesto avisa quando truncou.
- **A base oficial tem nomes mascarados.** 52 empresas do split trazem razão social composta só por `*`. O adaptador passou a descartar nome sem nenhuma letra e a contá-lo como linha descartada, em vez de entregar `********` como prospect.
- **O `fit_threshold` de 70 está filtrando corretamente:** empresas de representantes comerciais (461x) ficam em 60 e saem do CSV por padrão.

O próximo ajuste estrutural é particionar o recorte (uma cidade ou um segmento por campanha) ou trocar o corte por amostragem determinística — aumentar `limit` só aumenta o viés.

## 5d. Coleta integral validada — competência 2026-11, UF SC (17/11/2026 local; 18/11 UTC)

O catálogo oficial foi percorrido sem lacunas: 10 partições `Estabelecimentos0–9`, 10 partições `Empresas0–9` e os sete auxiliares publicados (`Simples`, `Cnaes`, `Municipios`, `Naturezas`, `Qualificacoes`, `Paises`, `Motivos`). A ingestão foi retomada de checkpoints e concluída sem rebaixar o escopo nacional dos arquivos de origem.

| Verificação no DuckDB | Resultado |
|---|---:|
| Estabelecimentos em SC | 3.639.756 |
| Bases CNPJ distintas nos estabelecimentos | 3.493.669 |
| Empresas materializadas | 3.493.669 |
| Bases de estabelecimento sem empresa correspondente | 0 |
| Bases duplicadas na tabela de empresas | 0 |
| Registros Simples/MEI associados a SC | 2.592.381 |
| Municípios / CNAEs | 5.572 / 1.359 |
| Partições Estabelecimentos / Empresas registradas | 10 / 10 |

As durações abaixo são segundos medidos por etapa, acumulados no log de eventos durante a coleta retomável; não representam um único intervalo contínuo de relógio. `Estabelecimentos1.csv` já estava materializado antes desta execução e foi reutilizado.

| Partição | Estabelecimentos: linhas / s | Empresas: linhas / s |
|---|---:|---:|
| 0 | 1.562.420 / 245,351 | 1.824.855 / 87,328 |
| 1 | 212.880 / reutilizado | 216.367 / 16,251 |
| 2 | 245.730 / 42,488 | 190.083 / 15,604 |
| 3 | 233.896 / 45,712 | 171.980 / 15,745 |
| 4 | 218.669 / 43,094 | 158.302 / 16,034 |
| 5 | 250.161 / 39,596 | 166.271 / 15,514 |
| 6 | 224.498 / 47,258 | 175.430 / 14,206 |
| 7 | 224.757 / 46,916 | 190.970 / 18,863 |
| 8 | 250.274 / 109,933 | 195.213 / 16,709 |
| 9 | 216.471 / 74,951 | 204.198 / 15,887 |

`Simples.csv` levou 118,750 s e materializou 2.592.381 linhas. As partições 8 e 9 de estabelecimentos precisaram de 2 e 3 substituições de bytes C1, respectivamente. A validação final encontrou somente `uf=SC`, nenhuma base CNPJ de estabelecimento sem empresa e nenhuma duplicidade de base na tabela de empresas.

O arquivo final foi gravado em `JarvisData/prospecting/2026-11/prospecto-2026-11.duckdb`; o snapshot `logs/collection-status.json` terminou em `completed` e o serviço de coleta ficou parado.

## 5c. Filtros cadastrais ampliados

A pesquisa via DuckDB também aceita: matriz/filial, códigos de situação cadastral, bairro, CEP, data de início, porte cadastral, natureza jurídica, capital social, Simples/MEI, país, motivo da situação, situação especial e presença de telefone/e-mail/fax. Os filtros de Simples/MEI exigem a ingestão do arquivo Simples; se estiver ausente, a consulta falha explicitamente.

Para ingerir arquivos auxiliares disponíveis na pasta, o comando aceita automaticamente Simples.csv, Naturezas.csv, Qualificacoes.csv, Paises.csv e Motivos.csv. Também é possível informar caminhos explícitos com --simples, --legal-natures, --qualifications, --countries e --situation-reasons.

A execução direta por CSV não suporta os filtros avançados: ela falha com mensagem explícita em vez de ignorá-los. Use o DuckDB para essas consultas.

## 6. Ajustar o ICP

- `weights`: distribua o que realmente distingue o comprador. Critério configurado sem peso é rejeitado na carga.
- `fit_threshold`: com `industry=0.4` e `territory=0.6`, o limite 70 exige que o setor também case; 60 aceitaria quem está só na região.
- `minimum_confidence`: abaixo disso o prospect sai com `verificar=sim`.
- A base oficial não publica número de funcionários: `employee_count` fica ausente e o critério de porte fica `unknown` — não preencha por estimativa.

## 7. Hipóteses da campanha inicial (nosso ICP)

O arquivo marca explicitamente que o recorte é hipótese: atacado, construção/obras, metalmecânica, máquinas e manutenção na Grande Florianópolis. Nada disso foi validado por resultado comercial.

Critério de invalidação sugerido: se depois de 20 abordagens humanas menos de ~10% responderem, o problema pode ser o recorte (CNAE) ou a oferta — rever a campanha antes de aumentar volume.

## 8. Limites e proibições

- Varredura em Python puro sobre dezenas de milhões de linhas: serve para carga mensal, não para consulta interativa. Para consulta repetida, materialize os CSVs em DuckDB/PostgreSQL.
- Os valores de telefone/e-mail não são devolvidos pelo domínio nem pelo MCP. O DuckDB mantém as colunas originais sob acesso local e permite filtrar apenas presença (has_phone, has_email, has_fax). Isso não autoriza contato; outreach continua sujeito a finalidade, retenção, revisão humana e opt-out.
- Google Places não pode ser usado como base (os termos proíbem armazenar nome/endereço); ver [JARVIS_PROSPECTO_SOURCES.md](JARVIS_PROSPECTO_SOURCES.md).
- O `tenant_id` da campanha é rótulo local de operador. Uma API futura deve resolver o tenant por membership autenticada, nunca por este arquivo.
- Nada é enviado automaticamente: `DO_NOT_CONTACT` é terminal e o envio continua humano.


## 9. Uso interno pelo Jarvis

O mesmo store DuckDB usado pelo CLI pode ser lido pelo Android MCP (com sessão autorizada) e pela janela Prospecto do HUD Global Desktop. O adaptador não cria nem baixa a base automaticamente: ele abre o arquivo configurado em modo de leitura.

Configure `JARVIS_PROSPECTO_STORE_PATH` no processo Android MCP ou no servidor local do HUD Desktop. Se não for definido, o adaptador procura `data/prospecting/cnpj.duckdb` na raiz do repositório.

Exemplos de configuração (substitua o caminho pelo local real do arquivo):

**Windows PowerShell**
```powershell
$env:JARVIS_PROSPECTO_STORE_PATH = "D:\JarvisData\prospecting\cnpj.duckdb"
```

**Termux**
```bash
export JARVIS_PROSPECTO_STORE_PATH="$HOME/.local/share/jarvis/prospecting/cnpj.duckdb"
```

A janela **Prospecto** no HUD Global chama o endpoint local autenticado `/api/prospecting/search`; a pesquisa não é executada no navegador nem abre uma conexão DuckDB no frontend. O endpoint usa o mesmo adaptador Nexus. A rota de lookup `/api/prospecting/lookup` também é local e autenticada.

As ferramentas MCP disponíveis são registradas somente no Android MCP e passam pelo Tool Dispatcher. Para autorizá-las, crie/pareie uma sessão com o perfil `termux_jarvis`. Sessões existentes não recebem novas capabilities automaticamente; se a sessão atual foi criada antes desta alteração, será necessário revogá-la e parear novamente com esse perfil. Não revogue uma sessão ativa sem confirmar que não há outra operação dependente dela.

Exemplo para criar o novo perfil, depois de revogar a sessão anterior pelo fluxo normal:

```bash
PYTHONPATH="$PWD" python -m app.adapters.infrastructure.session_authorization create --profile termux_jarvis
```

As ferramentas MCP disponíveis são:

- `prospecting.companies.search`: recebe `uf`, `cnae_prefixes`, opcionalmente `municipalities`, `only_active`, `include_secondary_cnae`, `limit` (1–100) e `after_cnpj_basico`.
- `prospecting.companies.lookup`: consulta um CNPJ completo de 14 dígitos e identifica um estabelecimento exato.

Exemplo de pesquisa:

```json
{
  "uf": "SC",
  "municipalities": ["São José", "Florianópolis"],
  "cnae_prefixes": ["4120", "2511"],
  "only_active": true,
  "include_secondary_cnae": true,
  "limit": 50
}
```

A busca por segmento retorna um resultado por raiz CNPJ (8 dígitos), com um CNPJ completo representativo. Para investigar uma filial específica, use a consulta exata por CNPJ. Quando `truncated=true`, continue com o valor de `next_cursor` em `after_cnpj_basico`.

O arquivo DuckDB é local ao host: configurar o caminho no Android não disponibiliza automaticamente o arquivo do Desktop, e vice-versa. O Android MCP aplica o perfil de sessão e o Tool Dispatcher; o HUD Desktop aplica o token local e o guardião de rede privada. A distribuição/host definitivo da base precisa ser escolhido separadamente. O banco está coberto pelo `.gitignore`; não o envie ao Git.

Essas ferramentas apenas pesquisam dados públicos e devolvem proveniência. Não coletam telefone/e-mail e não enviam mensagens ou contatos.


## 7. Prospecção ativa multicanal

A descoberta de empresas não envia mensagens automaticamente. Para preparar e executar contatos com auditoria, regras de não contato e aprovação, consulte [Jarvis Prospecto — outbound outreach](JARVIS_PROSPECTO_OUTREACH.md).

O fluxo inicial é:
1. Preparar um plano de contato por empresa/canal.
2. Registrar base e evidência revisadas.
3. Aprovar o plano pela sessão autenticada.
4. Despachar pelo relay HTTPS configurado para WhatsApp, e-mail, telefone ou formulário institucional.

Sem relay e credenciais configurados, o despacho falha fechado. A descoberta da campanha não envia mensagens. O enriquecimento de contatos é uma etapa local e separada, que lê os telefones/e-mails institucionais declarados nos estabelecimentos da base CNPJ, sem scraping de sites, sem contornar CAPTCHA e sem criar planos de contato.

### Enriquecer o CSV com contatos oficiais

Depois de validar a campanha, gere uma cópia enriquecida do CSV. O arquivo original não é alterado:

```bash
PYTHONPATH="$PWD" python scripts/prospecto_enrich_contacts.py \
  --campaign-csv artifacts/prospecto/campanha.csv \
  --store "$HOME/JarvisData/prospecting/2026-11/prospecto-2026-11.duckdb" \
  --out artifacts/prospecto/campanha-contatos.csv
```

O processo consulta estabelecimentos ativos de toda a raiz CNPJ, prioriza a matriz e agrega filiais sem repetir destinos. Telefones são normalizados para E.164 brasileiro quando DDD e número têm formato válido; e-mails são normalizados em minúsculas. Valores inválidos ficam em colunas de auditoria, não nas colunas de contato utilizável. Fax não é tratado como telefone comercial. Destinos iniciados por `+` recebem apóstrofo de proteção contra execução como fórmula em planilhas; remova esse prefixo ao importar o CSV para um sistema que exija E.164 literal.

O comando não sobrescreve um arquivo existente; use `--force` apenas quando quiser substituí-lo. O CSV acrescenta `telefone_ligacao`, `telefone_whatsapp`, `email`, `telefone_nao_normalizado`, `email_invalido`, `contato_fonte`, `contato_fonte_cnpjs`, `contato_dataset_store`, `contato_coletado_em` e `contato_supressao_status`. A proveniência identifica a fonte oficial, os CNPJs de estabelecimento que forneceram os dados, o arquivo DuckDB e o instante de extração. O DuckDB atual não preserva a partição original por linha; portanto, não se declara uma partição CSV específica como origem.

O enriquecedor consulta `JARVIS_PROSPECTO_OUTREACH_DB` (ou o banco local padrão) em modo somente leitura. Bloqueios por empresa, canal e destino são respeitados: um telefone bloqueado para ligação pode continuar disponível para WhatsApp somente se esse canal não estiver bloqueado. Se o banco não existir e não tiver sido explicitamente configurado, o status será `nao_verificado`; isso não significa autorização para contato. Se um caminho for explicitamente informado e estiver ausente, o processo falha fechado. O enriquecimento não aprova base legal, não substitui revisão LGPD e não envia mensagens.

### Gerar amostra estratificada para revisão humana

Para uma primeira validação comercial, gere uma amostra reproduzível com cinco empresas por município e setores principais distintos:

```bash
PYTHONPATH="$PWD" python scripts/prospecto_review_sample.py \
  --campaign-csv artifacts/prospecto/campanha-contatos.csv \
  --out artifacts/prospecto/revisao-humana-20.csv \
  --manifest artifacts/prospecto/revisao-humana-20.json
```

A seleção deduplica por CNPJ, distribui a escolha em rodízio entre municípios, exige um setor principal distinto por empresa e prioriza disponibilidade simultânea de telefone e e-mail, depois score de fit/confiança. Se não conseguir cumprir todas as cotas, falha sem publicar CSV ou manifesto parcial. O manifesto inclui SHA-256 da origem e do resultado, regras de seleção, distribuição e limitações.
A execução pode ser encadeada no mesmo comando da campanha, sem alterar a descoberta nem a qualificação:

```bash
PYTHONPATH="$PWD" python scripts/prospecto_run.py \
  --campaign config/prospecting/campaigns/jarvis-prospecto-grande-florianopolis.json \
  --store "$HOME/JarvisData/prospecting/2026-11/prospecto-2026-11.duckdb" \
  --preset todos-os-setores-grande-florianopolis \
  --out artifacts/prospecto \
  --enrich-contacts --review-sample
```

`--enrich-contacts` exige `--store`, consulta o banco de não contato configurado em `JARVIS_PROSPECTO_OUTREACH_DB` (ou o caminho local padrão) e cria um CSV separado. `--review-sample` exige `--enrich-contacts`. O pipeline mantém o CSV original da campanha, o CSV enriquecido e a amostra de revisão como artefatos distintos. Os caminhos de revisão existentes nunca são sobrescritos; use outro diretório para uma nova rodada e preservar qualquer anotação humana anterior.

O CSV inclui campos para decisão comercial, responsável, observações e próximo passo. `contato_autorizado` começa sempre como `não`; a amostra é apenas para validação humana, não uma autorização de prospecção. O score de fit não representa intenção de compra: na campanha atual todos os registros têm a mesma pontuação e não há sinal de intenção validado.


## 8. Demand matching: B2B, B2C and C2B

Prospecto now supports private demand requests in addition to company discovery. See [Demand matching](JARVIS_PROSPECTO_DEMAND_MATCHING.md) for the request contracts, MCP tools, privacy rules and current source limitations.

The Android profile capability is `prospecting.demand.manage`. Existing paired sessions do not inherit it; re-pair the `termux_jarvis` profile after deploying the change.

## Enriquecimento OSINT passivo de domínios

O módulo app/application/prospecting/osint_enrichment.py executa uma primeira camada de OSINT empresarial sobre domínios já declarados no CSV de contatos:
- site: domínio informado no cadastro/campanha;
- domínio de e-mail corporativo: somente quando não pertence à lista de provedores públicos/gratuitos conhecidos.

O módulo não adivinha domínios a partir da razão social. Domínio derivado de e-mail é uma associação candidata (pode pertencer a contabilidade, agência ou fornecedor), não prova de propriedade da empresa.

Para cada domínio:
1. Registra a origem como domain_candidate.
2. Consulta A/AAAA pelo resolvedor do sistema e persiste somente IPs globalmente roteáveis.
3. Só faz GET HTTPS da página inicial quando há resposta DNS pública; não segue redirecionamentos.
4. Compara CNPJ e tokens do nome empresarial com o HTML, classificando a identidade como cnpj_match, name_match ou unverified.
5. Consulta RDAP e persiste apenas nome do domínio, status, nameservers e datas de eventos. Entidades/vCards e contatos pessoais são descartados.

A evidência é append-only em SQLite, com deduplicação por fingerprint, hash SHA-256, URL/origem, data e confiança de associação entre o domínio e o CNPJ (não a confiabilidade técnica isolada da resposta DNS/RDAP). O CSV de entrada nunca é alterado. Nenhuma mensagem, formulário ou ligação é enviada.

Execução-piloto (padrão limitado a 20 empresas):

\`\`\`bash
proot-distro login debian -- bash -lc '
cd /data/data/com.termux/files/home/Jarvis_Xerife_repo
V=/data/data/com.termux/files/home/.venvs/jarvis-prospecto/bin/python
PYTHONPATH="$PWD" "$V" scripts/prospecto_osint.py \
  --input artifacts/prospecto/ARQUIVO-contatos.csv \
  --limit 20 \
  --store /data/data/com.termux/files/home/JarvisData/prospecting/2026-11/osint/evidence.sqlite3 \
  --out /data/data/com.termux/files/home/JarvisData/prospecting/2026-11/osint/pilot-report.json \
  --evidence-out /data/data/com.termux/files/home/JarvisData/prospecting/2026-11/osint/pilot-evidence.csv
'
\`\`\`

Aumentar --limit é uma decisão explícita. A coleta é sequencial, com intervalo mínimo entre requisições HTTP. O banco pode ser reutilizado em execuções posteriores; evidências idênticas não são duplicadas.

Limitações desta primeira versão:
- Não executa descoberta por buscadores, redes sociais, scraping de páginas internas nem consultas a dados pessoais.
- Não consulta PNCP ainda: o endpoint público documentado de contratos é orientado por data de publicação e órgão; não foi confirmado um filtro direto por CNPJ do fornecedor que permita uma busca eficiente e completa por empresa. Não se fará varredura nacional de contratos como substituto.
- DNS A/AAAA é resolvido pelo sistema; MX, TXT/SPF, DKIM e DMARC ficam para a próxima extensão.
- Evidência domain_candidate não significa site oficial. Exigir correspondência por CNPJ/nome e revisão humana antes de promover domínio a oficial.

## Verificação de dados por atributo e reforço de fontes

O fluxo scripts/prospecto_verify_fields.py reforça cada atributo individualmente. Ele não substitui a linha da Receita nem escolhe automaticamente um vencedor entre fontes divergentes.

### Modelo de evidências

Cada observação é persistida em prospect_field_observations no SQLite de evidências, com:
- CNPJ da empresa e CNPJ do estabelecimento que originou o valor, quando conhecido;
- campo, valor original e valor normalizado;
- identificador, família, nome e URL da fonte;
- data de atualização declarada pela fonte e data em que o Jarvis observou o dado;
- método de verificação, confiança rubricada e metadados de contexto.

O ledger é append-only e deduplica a mesma observação. O relatório agrega duas visões:
- fields: visão da empresa, incluindo contatos de filiais;
- establishments: visão individual por CNPJ de estabelecimento.

O enriquecimento de contatos exporta contato_telefone_origens e contato_email_origens, mapeando cada telefone/e-mail para os estabelecimentos de onde foi extraído. Isso evita comparar o telefone de uma filial com o de outra como se fossem valores contraditórios.

### Fontes integradas

1. Receita Federal — DuckDB local: CnpjSnapshotProvider consulta o CNPJ exato e acrescenta razão social, nome fantasia, situação cadastral, endereço, CEP, município, UF, CNAE, telefones e e-mail. A data de referência é a competência mensal do snapshot, não a hora da consulta.
2. CNPJ.ws — API pública: complementa os campos cadastrais e fornece estabelecimento.atualizado_em. A API tem limite de 3 consultas/minuto; o Jarvis usa intervalo padrão de 21 segundos, registra tentativas no SQLite e aplica cooldown de 60 segundos após HTTP 429. Resultados consultados recentemente são reutilizados. A própria CNPJ.ws declara defasagem máxima de até 45 dias; ela compartilha linhagem de registros públicos com a Receita e, portanto, pertence à mesma família de fonte para fins de corroboracao.
3. Site e domínio de e-mail corporativo: o observador tenta o site informado ou, na ausência dele, um domínio candidato extraído de e-mail não pertencente a provedor público. Consulta DNS público, verifica robots.txt, limita a coleta à homepage e até três páginas internas de contato/sobre no mesmo host HTTPS, não segue redirecionamentos e coleta tel:, mailto:, texto visível e JSON-LD. A página só é considerada fonte corporativa confirmada quando há correspondência de CNPJ; correspondência apenas nominal continua como candidata para revisão.

Não há chamadas telefônicas, testes de WhatsApp, envio de e-mails ou submissão de formulários. Encontrar um telefone em uma página não prova que ele esteja ativo. Para telefone/e-mail extraído de site, a idade fica como desconhecida quando a página não publica Last-Modified; quando esse cabeçalho existe, ele é registrado como data da página, não como prova de validação do contato.

### Estados de avaliação

| Estado | Significado |
|---|---|
| corroborated | Mesmo valor observado por famílias de fontes independentes e atuais |
| single_source | Um único valor atual, sem corroboração independente |
| multiple_values_across_establishments | Contatos distintos pertencem a filiais diferentes |
| multiple_values_same_source / multiple_values_same_family | A fonte ou família registra vários valores; não é necessariamente conflito |
| multiple_contact_values | Há vários telefones/e-mails atuais; são candidatos de contato, não conflito por si só |
| same_family_conflict | Fontes da mesma linhagem discordam em atributo de valor único |
| conflict | Famílias independentes discordam em atributo de valor único |
| stale | A evidência ultrapassou a janela de atualidade do campo |
| unverified_candidate | O valor foi observado, mas a identidade do domínio/fonte ainda não foi confirmada |
| age_unknown / no_data | Não há data confiável de referência / não há observação |

Janelas iniciais: telefone e e-mail 60 dias; site 90; endereço/CEP/cidade 180; razão social e CNAE 365; situação cadastral 30. São políticas conservadoras configuráveis no módulo, não garantias de validade operacional. recommended_value(s) são sugestões de revisão; automatic_replacement_allowed permanece sempre false.

### Execução no Termux

Gere primeiro um CSV enriquecido que contenha os mapas de origem por telefone/e-mail:

    proot-distro login debian -- bash -lc '
    cd /data/data/com.termux/files/home/Jarvis_Xerife_repo
    V=/data/data/com.termux/files/home/.venvs/jarvis-prospecto/bin/python
    PYTHONPATH="$PWD" "$V" scripts/prospecto_enrich_contacts.py \
      --campaign-csv artifacts/prospecto/CAMPANHA.csv \
      --store /data/data/com.termux/files/home/JarvisData/prospecting/2026-11/prospecto-2026-11.duckdb \
      --out /data/data/com.termux/files/home/JarvisData/prospecting/2026-11/verification/contacts-with-origins.csv
    '

Depois execute a verificação da amostra:

    proot-distro login debian -- bash -lc '
    cd /data/data/com.termux/files/home/Jarvis_Xerife_repo
    V=/data/data/com.termux/files/home/.venvs/jarvis-prospecto/bin/python
    PYTHONPATH="$PWD" "$V" scripts/prospecto_verify_fields.py \
      --input /data/data/com.termux/files/home/JarvisData/prospecting/2026-11/verification/contacts-with-origins.csv \
      --limit 20 \
      --cnpj-store /data/data/com.termux/files/home/JarvisData/prospecting/2026-11/prospecto-2026-11.duckdb \
      --website \
      --store /data/data/com.termux/files/home/JarvisData/prospecting/2026-11/verification/field-evidence.sqlite3 \
      --out /data/data/com.termux/files/home/JarvisData/prospecting/2026-11/verification/field-assessment.json \
      --assessment-csv /data/data/com.termux/files/home/JarvisData/prospecting/2026-11/verification/field-assessment.csv
    '

A execução pode ser particionada com --limit N e --offset M; use o mesmo SQLite de evidências entre lotes. A API CNPJ.ws é opt-in: acrescente --cnpjws para consultá-la. Em uma seleção de 20 CNPJs, o intervalo público representa aproximadamente 6–7 minutos. Não executar em massa para dezenas de milhares de empresas usando o endpoint público.

O CSV de avaliação contém linhas de escopo company e establishment, com todos os candidatos e seus detalhes de proveniência. A linha original da campanha e o CSV de contatos não são modificados.
