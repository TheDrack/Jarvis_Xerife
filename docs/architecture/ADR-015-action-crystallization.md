# ADR-015 — Cristalização de ação (emancipação da ação)

Data: 2026-12-26. Decisão do Comandante, aprovada às 23h35.

## Princípio

Primeira vez raciocina, depois vira método automático. Quando o
Comandante pede algo novo (ex.: "abrir o YouTube"), o agente raciocina
e executa observando; mas tem obrigação de sair dessa execução com um
método automatizado gravado. Na próxima vez, o método executa de forma
determinística, sem rodar raciocínio de IA. O modelo só volta se o
método falhar — aí repara o método, gera nova versão e registra o
porquê.

Motivação medida: parser determinístico de voz responde em 2–4 ms;
cérebro levou ~10 s e falhou na mesma noite. Comando conhecido não
pode depender de modelo: latência, custo do free tier e
confiabilidade.

## O que já existia (não duplicar)

- Receitas com pós-condição no desktop/projetor e Set-of-Marks com
  observação/digest (PRs #952/#953/#955/#956).
- Grafo de navegação que aprende rotas de transições verificadas
  (`navigation_gps`), desktop.
- Parser determinístico de voz + fallback de cérebro
  (`/v1/voice/chat`, PRs #970/#971).
- `CrystallizerEngine` existente é escrita de código em caminhos
  autorizados — outra coisa, nome reaproveitado aqui só no conceito.

O que faltava é o ciclo fechado pedido → método → execução sem modelo
→ falha → reparo versionado, com o mesmo contrato nas plataformas.

## Contrato (fatia 1, esta PR)

`app/domain/action_crystallization.py`, puro e testado:

- `CrystallizedMethod`: nome, intenção normalizada parametrizável,
  plataforma, passos com alvo estável (app/pacote/intent/rótulo/id/
  URL/tecla; coordenada só com verificação), pré/pós-condição,
  risco, versão, origem, contadores e último reparo com o porquê.
- `execute_method`: casa intenção, executa sem modelo, confere
  pós-condição de passo e final; falha escala para reparo, nunca
  repete chute. Risco/irreversível exige confirmação dele a cada vez.
- `crystallize`: trajetória bem-sucedida vira método; risco só ativa
  com confirmação; segredo, login ou dado pessoal embutido é
  recusado, não sanitizado em silêncio.
- `repair` + `MethodRegistry`: reparo gera nova versão auditável com
  motivo; rollback reativa versão anterior sem apagar histórico.

## Regras de persistência

Código no repositório, dados no Supabase/aparelho. Método aprendido em
aparelho é dado, não commit automático. A persistência (tabela
append-only de versões + ponteiro ativo, padrão dos recibos do ledger)
é fatia seguinte e DDL em produção segue gate do Comandante.

## Fatias seguintes

1. Persistência de métodos (prova em descartável primeiro).
2. Executor no Remote/Launcher: pedido casa método → executa,
   histórico de voz três lados registra "método automático" com
   latência; falha escala ao cérebro.
3. Cristalizador ligado à trajetória do cérebro/Pilot: sucesso
   verificado propõe método; simples/reversível ativa com registro e
   desfazer fácil; risco só com confirmação.
4. Reparo assistido: tela mudou → cérebro repara, nova versão,
   motivo registrado.
5. Prova real ponta a ponta no projetor: primeira vez com raciocínio,
   segunda o mesmo pedido sem chamada de modelo, evidência no
   histórico.

O contrato espelha para celular e desktop; cada plataforma tem seu
executor de passos e seu conferidor de pós-condição.
