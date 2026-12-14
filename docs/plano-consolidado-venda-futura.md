# Plano consolidado — problemas da venda futura

Estado: implementação parcial no worktree `feat/sanitizacao-venda-futura-20261111`.
Nenhuma correção deste documento deve ser aplicada ao SAP sem prévia, homologação
e conferência contábil. A escolha de outra data contábil ainda depende de teste
no Service Layer da empresa HMG e não foi habilitada.

## 1. Corrigir o fluxo de liberação para devolução

O botão "Liberar nota para devolução" ainda pode deixar a nota marcada como
liberada se o cancelamento da conciliação falhar. O endpoint também pressupõe
uma única conciliação, não trata uma repetição da operação e não confirma que a
nota é uma entrega de venda futura.

1. Validar a nota e identificar as conciliações pertinentes antes de alterar
   qualquer documento.
2. Tratar todos os números distintos de conciliação relevantes. A consulta já
   usa DISTINCT; o endpoint ainda precisa tratar múltiplos números.
3. Definir uma sequência ou transação que não deixe os campos da nota alterados
   quando o cancelamento da conciliação falhar, com recuperação verificável.
4. Tornar a operação idempotente: uma nota já liberada deve ter resultado
   explícito, sem repetir cancelamentos.
5. Definir quando o adiantamento é reaberto e orientar na tela o campo exigido
   pelo SAP ao criar a devolução.

Referência: `TODO-botao-devolucao-venda-futura.md`.

## 2. Ampliar a sanitização

A sanitização atual cobre reclassificações VFEC com nota cancelada ou devolvida.
A "Fila de Trabalho da Venda Futura" (sap-reports, ID 40, versão 3) apontou
27 ocorrências para essa rotina. A aptidão de cada uma depende da prévia.

A mesma fila apontou 11 ocorrências VFET sem estorno que a rotina não cobre:
5 notas devolvidas e 6 canceladas. Implementar um caminho específico para
VFET, pois esses lançamentos podem não ter a apropriação do fluxo VFEC.

1. Identificar nota, reclassificação, pernas contábeis, conciliações e eventual
   devolução ou cancelamento. Conferir parceiro, filial, conta e valores.
2. Mostrar na prévia as ações exatas por item e distinguir VFEC, VFET apto e
   casos apenas para conferência.
3. Aplicar somente quando vínculo e valores forem inequívocos. Devolução
   parcial, vínculo ambíguo, VFDV já existente ou conciliação com terceiros
   permanecem para análise manual.
4. Executar e verificar o conjunto de ações por item, sem presumir que o
   procedimento VFEC serve para VFET.

Os demais casos da fila — conta contábil errada, devolução sem vínculo,
VFEC sem apropriação, reclassificação duplicada e entrega não apropriada —
continuam atribuídos à Contabilidade ou à TI para tratamento próprio.

## 3. Controlar a data contábil das correções

O fluxo atual usa `Invoices(id)/Cancel` e `JournalEntries(id)/Cancel` sem
informar data. Em homologação, o SAP gerou documentos na data dos originais.
**Todos os novos lançamentos da correção devem usar a data corrente do SAP no
dia da operação**, inclusive cancelamentos e estornos. A data não é escolhida
pelo operador e a data original só pode coincidir por acaso com o dia da operação.
A rotina não deve reabrir períodos automaticamente.

1. Confirmar no SAP instalado as datas de lançamento, documento e fiscais
   produzidas por cada cancelamento, estorno e reconciliação do lote.
2. Usar `InvoicesService_Cancel2` com `DocEntry` e `DocDate` igual à data
   corrente do SAP, depois de homologar uma nota de origem em período fechado,
   a operação dentro do changeset e os reflexos fiscais. O ensaio com origem
   em período aberto confirmou que `Cancel2` respeita `DocDate` nesta instalação.
3. Investigar uma operação suportada para estornar `JournalEntries` na data
   corrente do SAP. O `Cancel` atual ignora a data enviada. Se não houver, desenhar e
   homologar uma reversão contábil que preserve vínculos, saldos e auditoria;
   não presumir equivalência com o cancelamento nativo.
4. Homologar VFEC e VFET com origem em período fechado: atomicidade,
   cancelamento da apropriação, estorno da reclassificação, reconciliações,
   liberação do adiantamento, contas, valores, datas e reflexos fiscais.
5. Mostrar na prévia a data corrente do SAP e o período de cada novo lançamento.
   Impedir a aplicação enquanto não houver caminho completo homologado para
   o item ou se o período do dia da operação estiver fechado.
6. Reler documentos e períodos imediatamente antes da escrita. Conferir as
   datas efetivas depois. Divergência deve resultar em CONFERIR, sem repetir
   a operação automaticamente.

## 4. Critérios de conclusão

- A liberação para devolução não deixa a nota marcada como liberada quando
  sua conciliação permanece ativa.
- A prévia separa VFEC, VFET apto e casos para conferência.
- Um caso com origem em julho fechado é corrigido integralmente na data do dia
  da operação, sem novos lançamentos em julho.
- Cada execução registra documentos, datas, valores e resultado da conferência.
- Uma nova execução dos relatórios mostra quais ocorrências foram resolvidas
  e quais continuam com Contabilidade, TI ou Comercial/financeiro.

Referências: `docs/sanitizacao-contratos.md`, relatório "Venda futura —
divergências de contrato" (sap-reports, ID 12) e "Fila de Trabalho da Venda
Futura" (sap-reports, ID 40).

## 5. Andamento em 11/11/2026

- Criados worktrees isolados de backend e frontend; ambos têm alterações locais não publicadas.
- O botão de devolução agora seleciona apenas conciliações manuais entre a nota e um VFEC válido,
  cancela números distintos, verifica a ausência de conciliações antes de alterar a nota e trata
  a repetição de uma nota já liberada.
- A prévia passou a listar VFET, além de VFEC, com tipo e data original. VFET permanece
  bloqueado por padrão até homologação específica (`venda-futura.sanitizacao.vfet-homologado`).
  A aplicação consulta OFPR e só permite o `Cancel` nativo quando as datas originais
  coincidem com a data corrente do SAP e o período está aberto; a verificação é refeita
  imediatamente antes da escrita. Reconciliações com terceiros ficam para conferência.
- Testes automatizados locais foram executados. Os `INSERT` usados nas fixtures SQL ocorrem
  somente em SQLite em memória; nenhum `INSERT` foi enviado ao SAP ou à HMG.
- Pendente: definir estorno de `JournalEntries` na data da operação, homologar saldos, vínculos,
  reflexos fiscais e períodos fechados. Até isso ocorrer, correções de período fechado ficam
  bloqueadas e não podem ser declaradas resolvidas.

## 6. Conexão HOMOLOG em 12/11/2026

- O `application.properties` do checkout original apontava para `HOMOLOG2`. O arquivo local
  ignorado pelo Git foi copiado para este worktree, com `sap.service.layer.companyDB=HOMOLOG`.
- Login, leitura de nota e metadados do Service Layer HOMOLOG responderam HTTP 200.
  Nenhum documento foi alterado. O metadado expõe `InvoicesService_Cancel2`, `StornoDate`
  e `UseAutoStorno`; isso não comprova ainda que as datas possam ser mudadas em lançamentos
  já postados.
- O arquivo local não tem `odbc.base-url` nem `odbc.api-key`. A prévia completa e a
  comparação dos casos atuais no HANA ainda dependem dessa conexão de leitura.
- Em 12/11, foi verificado que os arquivos locais de configuração apontavam `HOMOLOG2`.
  O `application.properties` dos dois checkouts e as variáveis locais de infraestrutura
  `sap_service_hmg_company_db` e `sap_odbc_hmg_schema` foram alinhados para `HOMOLOG`.
  Isso não altera automaticamente o stack já implantado; confirmar o schema efetivo do
  gateway ODBC antes de executar a prévia.
- O projeto `sap-odbc` local foi executado em `localhost:2021` com schema e allowlist
  `HOMOLOG`, preservando a instância antiga na porta 2020. A consulta de leitura confirmou
  `CURRENT_SCHEMA=HOMOLOG`. As consultas da prévia retornaram 55 reclassificações distintas
  (39 VFEC e 16 VFET em 31 contratos), 110 pernas, 45 apropriações e 196 linhas de
  reconciliação, sem truncamento. Nenhum documento SAP foi alterado.
- As SQLs da sanitização precisaram qualificar as tabelas pelo `CompanyDB` para passar
  na allowlist do gateway. A correção foi aplicada somente no worktree do backend.

## 7. Teste local contra HOMOLOG em 12/11/2026

- A instância local preexistente do `sap-odbc` na porta 2020 continuou em `HOMOLOG2` e não
  foi interrompida. Uma segunda instância foi iniciada apenas em `127.0.0.1:2021`, usando o
  `application-local.yaml` local com schema e allowlist `HOMOLOG`. A consulta
  `CURRENT_SCHEMA` confirmou `HOMOLOG`.
- O backend do worktree foi configurado localmente para `odbc.base-url=http://127.0.0.1:2021`.
  O arquivo contém credenciais e é ignorado pelo Git; nenhuma chave foi versionada.
- O teste de integração `SanitizacaoContratoHomologacaoIT`, explicitamente habilitado por
  `RUN_SAP_HMG_READ_ONLY=1`, executou `consulta.buscar()` sem escrita. Resultado: 55
  reclassificações distintas, 39 VFEC, 16 VFET, 31 contratos; zero itens aptos.
  Impedimentos agregados: 50 períodos de origem não abertos (49 `C`, 1 `Y`), 16 VFET
  aguardando homologação, 15 com VFDV ativo, 5 com ambas as pernas reconciliadas,
  5 com reconciliação manual envolvendo terceiro, 3 devoluções parciais/sem comprovação
  integral e 1 devolução aguardando estorno automático. Os motivos podem coexistir no
  mesmo item. Nenhum documento foi alterado no SAP.
- Próximo trabalho: implementar data corrente do SAP para cancelamento de
  apropriação e reversão da reclassificação; depois reexecutar a prévia e validar cada
  resultado contábil. Os 55 candidatos ainda não estão resolvidos.

## 8. Ensaio de data contábil em HOMOLOG — 12/11/2026

- O teste foi executado por clientes locais, sem alterar o serviço implantado. Foram usados
  documentos próprios de teste, identificados com marcador `CODX-DATE`/`CODX-INV-DATE`.
- Lançamento contábil 1537705: origem em 15/10/2026, duas linhas de R$ 0,01 na mesma
  conta patrimonial (saldo líquido zero). `POST JournalEntries(1537705)/Cancel` com corpo
  `{"ReferenceDate":"2026-11-12"}` respondeu 204, mas o estorno vinculado 1537707 saiu
  **em 15/10/2026**. O `Cancel` nativo ignorou a data informada. Ambos os documentos
  pertencem a períodos abertos no ensaio.
- Nota de serviço de teste 275175, DocTotal R$ 0,01, origem em 12/11/2026: a ação
  `InvoicesService_Cancel2` com `Document.DocEntry=275175` e
  `Document.DocDate=2026-11-13` respondeu 204. A nota canceladora 275176 saiu em
  **13/11/2026**; seu lançamento contábil 1537714 também tem `RefDate=13/11/2026`.
  A nota original está `CANCELED=Y` e a canceladora `CANCELED=C`.
- A criação da nota exigiu `U_preco_base` na linha e `SequenceCode=29`, conforme regras
  locais do SAP. Nenhuma tentativa anterior de nota foi gravada.
- O ensaio comprova que **a data da nota de cancelamento pode ser escolhida por Cancel2
  nesta instalação**. Ele não comprova cancelamento de nota cuja origem esteja em período
  fechado. Para o lançamento contábil, `Cancel` continua inadequado para mudar a data;
  `StornoDate`/`UseAutoStorno` e uma reversão manual ainda precisam de validação de
  vínculo, execução e saldos antes de habilitar correções de período fechado.
  A data 13/11 foi usada somente para testar a capacidade da API; pela regra definida
  depois do ensaio, a rotina deve enviar exclusivamente a data do dia da operação.

## 9. Regra de data fixada em 12/11/2026

- O destino contábil é sempre `CURRENT_DATE` do SAP lido na operação, sem campo para
  escolha de data. A prévia exibe essa data e a aplicação a relê antes do changeset.
- Como o `JournalEntries(id)/Cancel` ignorou a data enviada no ensaio, o código bloqueia
  o lote nativo quando a reclassificação ou alguma apropriação ativa tem data original
  diferente da data da operação, mesmo que o período original ainda esteja aberto.
- A verificação posterior só marca `APLICADO` quando todos os novos documentos foram
  lançados na data da operação. Divergências ficam em `CONFERIR`, sem repetição automática.
- A prévia de leitura em HOMOLOG após esta regra encontrou 55 candidatos (39 VFEC e
  16 VFET), todos bloqueados porque a data original difere do dia da operação.
- Continua pendente o caminho completo para documentos antigos: testar `Cancel2` com
  origem fechada e homologar um estorno de lançamento contábil datado no dia da operação,
  com seus vínculos e saldos. Até essa etapa, os casos históricos permanecem bloqueados.

## 10. Ensaio de estorno de lançamento na data do dia — 16/11/2026

Teste `EstornoLancamentoDataHomologacaoIT` (HOMOLOG, lançamentos de R$ 0,01 marcados
`CODX-STORNO`, mesmas pernas de uma reclassificação: cliente na conta 1.1.2.001.00001 e
conta controle 2.1.2.001.00004). Origem em 15/10/2026, período aberto.

- **Estorno automático do SAP (descartado):** `PATCH UseAutoStorno=tYES, StornoDate=hoje`
  é aceito, mas nenhum estorno é gerado pela API — ele fica pendente para a tela
  "Reverter transações" do client. Com a marcação, `JournalEntries(id)/Cancel` passa a
  recusar (`-10 You cannot cancel this transaction`). Lançamento 1537740 desmarcado e
  cancelado em seguida.
- **Reversão manual (funciona):** lançamento novo com data de hoje e débito/crédito
  invertidos (1537739, original 1537738), conciliado perna a perna com o original
  (ReconNum 511039 e 511040). O SAP não marca vínculo de estorno (`Original` aponta para
  o próprio lançamento): o vínculo precisa ficar em `Reference`/`TransCode`/memo.
- Não testado: original em período fechado (não há como criar lançamento de teste em
  período fechado). A reversão é lançada hoje; falta confirmar que a reconciliação aceita
  pernas de período fechado.

### Cancelamento de conciliação — 16/11/2026

- `InternalReconciliationsService_Cancel` só aceita `ReconNum`: enviar data dá
  `-1000 Property 'CancelDate' ... is invalid`. O registro de cancelamento (`Canceled='C'`,
  tipo 7) herda a data da conciliação original; em produção, 99% dos cancelamentos dos
  últimos 180 dias ficaram assim, mesmo feitos meses depois. Conciliação sem diferença não
  gera lançamento contábil, então essa data não lança nada em período antigo.
- Período fechado (`PeriodStat='C'`): a conciliação VFEC 502601 (28/08/2026) foi cancelada
  pela API sem erro (cancelamento 511044, datado 28/08) e refeita com as mesmas linhas e a
  mesma data (511045). O SAP não barra conciliação nem seu cancelamento por período fechado.
  Período travado (`'Y'`, 2025 e antes) não foi testado.
