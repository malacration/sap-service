-- Lista de contratos de venda futura: uma pagina, do mais novo ao mais velho (data de criacao e DocEntry), com os valores e os
-- sinais baratos. As pernas soltas sao outra consulta (PernasSoltasContratoService); aqui so entra o resultado dela (:problemas).
--   Entregue  = notas de entrega menos devolucoes, pelo valor com frete antes de abater adiantamentos (DocTotal + DpmAmnt).
--               A selecao dos documentos e a mesma de StatusContratoVendaFuturaService.entregas.
--   AEntregar = por item, contratado menos entregue liquido (conta de saldo-itens-contrato.sql, nunca negativo) x preco negociado,
--               sem frete. Item em duas linhas com precos diferentes: preco medio.
--   Contrato cancelado nao tem nada a entregar (AEntregar nulo) e nunca e Desbalanceado, Pendente nem Vencido (decisoes do usuario
--   de 2026-12-30).
--   Desbalanceado = |total com frete - adiantamentos| > 0,10. Cada adiantamento conta como em
--               AdiantamentoContrato.valorConsiderado (devolvido: so o que foi pago; credito de devolucao: nada).
--   Diferenca = o mesmo total menos os adiantamentos: positiva falta adiantamento, negativa sobra. Recebido = quanto do que esta em
--               Adiantamentos ja foi pago (fechado no SAP conta inteiro, mesmo sem recebimento: AdiantamentoContrato.disponivel).
--   FreteAEntregar = frete do contrato menos o ja cobrado nas notas (FreteResidualContrato: vale o negociado, e a devolucao abate).
--               Sem quantidade pendente, ou com o frete todo cobrado, as proximas notas nao levam frete: zero.
--               As colunas desta linha e da anterior, com TotalContrato, so aparecem no resumo do detalhe (ContratosListaService.resumo).
--   Vencido   = adiantamento valido (nem cancelado nem devolvido) com saldo em aberto e vencimento antes de :hoje.
-- :apos* = ultima linha da pagina anterior (0 = primeira): contrato criado entre uma pagina e outra nao repete nem esconde linha.
-- "Total" = todos os contratos do filtro, nao so os desta pagina.
WITH alvo AS (
    SELECT c."DocEntry", c."U_dataCriacao" AS "Criado", c."U_status" AS "Status", c."U_valorFrete" AS "Frete"
    {{contratos-visiveis:c}}
      AND (:soProblemas = 0 OR c."DocEntry" IN (:problemas))
), contratado AS (
    SELECT l."DocEntry" AS "Contrato", l."U_itemCode" AS "Item", SUM(l."U_quantity") AS "Qtd",
           SUM(l."U_quantity" * l."U_precoNegociado") AS "Valor"
    FROM "@AR_CF_LINHA" l
    INNER JOIN alvo a ON a."DocEntry" = l."DocEntry"
    GROUP BY l."DocEntry", l."U_itemCode"
), movimentos AS (
    SELECT n."U_venda_futura" AS "Contrato", l."ItemCode" AS "Item", l."Quantity" AS "Notas",
           CASE WHEN n."U_vf_estornada" = 1 OR EXISTS (
               SELECT 1 FROM "RIN1" b INNER JOIN "ORIN" d ON d."DocEntry" = b."DocEntry"
               WHERE b."BaseType" = 13 AND b."BaseEntry" = n."DocEntry" AND d."CANCELED" = 'N'
                 AND d."U_venda_futura" = n."U_venda_futura"
           ) OR EXISTS (
               SELECT 1 FROM "ITR1" a
               INNER JOIN "OITR" o ON o."ReconNum" = a."ReconNum" AND o."Canceled" = 'N'
               INNER JOIN "ITR1" k ON k."ReconNum" = a."ReconNum"
               INNER JOIN "ORIN" d ON d."TransId" = k."TransId"
               WHERE a."TransId" = n."TransId" AND d."CANCELED" = 'N' AND d."U_venda_futura" = n."U_venda_futura"
                 AND NOT EXISTS (SELECT 1 FROM "RIN1" b WHERE b."DocEntry" = d."DocEntry" AND b."BaseType" IN (13, 203))
           ) THEN l."Quantity" ELSE 0 END AS "Voltou", 0 AS "Devolvido"
    FROM "OINV" n
    INNER JOIN "INV1" l ON l."DocEntry" = n."DocEntry"
    INNER JOIN alvo x ON x."DocEntry" = n."U_venda_futura"
    WHERE n."CANCELED" = 'N' AND n."U_entrega_vf" = '1'
    UNION ALL
    SELECT n."U_venda_futura", l."ItemCode", 0, 0, l."Quantity"
    FROM "ORIN" n
    INNER JOIN "RIN1" l ON l."DocEntry" = n."DocEntry"
    INNER JOIN alvo x ON x."DocEntry" = n."U_venda_futura"
    WHERE n."CANCELED" = 'N' AND l."BaseType" <> 203
), entregue AS (
    SELECT "Contrato", "Item", SUM("Notas") - LEAST(SUM("Devolvido"), SUM("Voltou")) AS "Qtd"
    FROM movimentos
    GROUP BY "Contrato", "Item"
), saldo AS (
    SELECT c."Contrato", SUM(c."Valor") AS "Produtos",
           SUM(CASE WHEN c."Qtd" > IFNULL(e."Qtd", 0) THEN (c."Qtd" - IFNULL(e."Qtd", 0)) * c."Valor" / c."Qtd" ELSE 0 END) AS "AEntregar",
           MAX(CASE WHEN c."Qtd" - IFNULL(e."Qtd", 0) >= 0.0001 THEN 1 ELSE 0 END) AS "Pendente"
    FROM contratado c
    LEFT JOIN entregue e ON e."Contrato" = c."Contrato" AND e."Item" = c."Item"
    GROUP BY c."Contrato"
), documentos AS (
    SELECT n."U_venda_futura" AS "Contrato", n."DocTotal" + n."DpmAmnt" AS "Valor",
           (SELECT SUM(CASE WHEN g."U_frete_negociado" > 0 THEN g."U_frete_negociado" ELSE g."LineTotal" END)
            FROM "INV3" g WHERE g."DocEntry" = n."DocEntry" AND g."ExpnsCode" = 1) AS "Frete"
    FROM "OINV" n
    INNER JOIN alvo x ON x."DocEntry" = n."U_venda_futura"
    WHERE n."CANCELED" = 'N' AND n."U_entrega_vf" = '1'
      AND NOT EXISTS (SELECT 1 FROM "INV1" a WHERE a."DocEntry" = n."DocEntry" AND a."BaseType" = 203)
    UNION ALL
    SELECT n."U_venda_futura", 0 - (n."DocTotal" + n."DpmAmnt"),
           (SELECT 0 - SUM(CASE WHEN g."U_frete_negociado" > 0 THEN g."U_frete_negociado" ELSE g."LineTotal" END)
            FROM "RIN3" g WHERE g."DocEntry" = n."DocEntry" AND g."ExpnsCode" = 1)
    FROM "ORIN" n
    INNER JOIN alvo x ON x."DocEntry" = n."U_venda_futura"
    WHERE n."CANCELED" = 'N'
      AND (n."DpmAmntSC" = 0 OR NOT EXISTS (SELECT 1 FROM "RIN1" a WHERE a."DocEntry" = n."DocEntry" AND a."ItemCode" = :apropriacao))
      AND NOT EXISTS (SELECT 1 FROM "RIN1" a WHERE a."DocEntry" = n."DocEntry" AND a."BaseType" = 203)
), valor_entregue AS (
    SELECT d."Contrato", SUM(d."Valor") AS "Valor", SUM(IFNULL(d."Frete", 0)) AS "Frete" FROM documentos d GROUP BY d."Contrato"
), devolvido AS (
    SELECT DISTINCT l."BaseEntry" AS "Adiantamento"
    FROM "RIN1" l
    INNER JOIN "ORIN" n ON n."DocEntry" = l."DocEntry" AND n."CANCELED" = 'N'
    WHERE l."BaseType" = 203
), pago AS (
    SELECT l."DocEntry" AS "Adiantamento", SUM(l."SumApplied") AS "Valor"
    FROM "RCT2" l
    INNER JOIN "ORCT" p ON p."DocEntry" = l."DocNum" AND p."Canceled" = 'N'
    INNER JOIN "ODPI" d ON d."DocEntry" = l."DocEntry"
    INNER JOIN alvo x ON x."DocEntry" = d."U_venda_futura"
    WHERE l."InvType" = '203'
    GROUP BY l."DocEntry"
), titulos AS (
    SELECT d."U_venda_futura" AS "Contrato",
           SUM(CASE WHEN c."DocEntry" IS NOT NULL THEN 0 WHEN r."Adiantamento" IS NOT NULL THEN IFNULL(p."Valor", 0)
               ELSE d."DocTotal" END) AS "Considerado",
           SUM(CASE WHEN c."DocEntry" IS NOT NULL THEN 0 WHEN r."Adiantamento" IS NULL AND d."DocStatus" = 'C' THEN d."DocTotal"
               ELSE IFNULL(p."Valor", 0) END) AS "Recebido",
           MAX(CASE WHEN r."Adiantamento" IS NULL AND d."DocStatus" = 'O' AND d."DocTotal" > IFNULL(d."PaidToDate", 0)
               AND d."DocDueDate" < :hoje THEN 1 ELSE 0 END) AS "Vencido"
    FROM "ODPI" d
    INNER JOIN alvo x ON x."DocEntry" = d."U_venda_futura"
    LEFT JOIN devolvido r ON r."Adiantamento" = d."DocEntry"
    LEFT JOIN pago p ON p."Adiantamento" = d."DocEntry"
    LEFT JOIN "ORIN" c ON c."DocEntry" = d."U_TX_DocEntryRef" AND COALESCE(d."U_TX_DocTypeRef", 14) = 14
        AND c."U_venda_futura" = d."U_venda_futura"
    WHERE d."CANCELED" = 'N'
    GROUP BY d."U_venda_futura"
), sinais AS (
    SELECT a."DocEntry", a."Criado", IFNULL(v."Valor", 0) AS "Entregue", CASE WHEN a."Status" <> 'cancelado' THEN s."AEntregar" END AS "AEntregar",
           CASE WHEN a."Status" <> 'cancelado' THEN s."Pendente" ELSE 0 END AS "Pendente",
           CASE WHEN a."Status" <> 'cancelado' THEN IFNULL(t."Vencido", 0) ELSE 0 END AS "Vencido",
           CASE WHEN a."Status" <> 'cancelado'
               AND ABS(ROUND(s."Produtos" + IFNULL(a."Frete", 0), 2) - IFNULL(t."Considerado", 0)) > 0.10 THEN 1 ELSE 0 END AS "Desbalanceado",
           ROUND(s."Produtos" + IFNULL(a."Frete", 0), 2) AS "TotalContrato",
           ROUND(s."Produtos" + IFNULL(a."Frete", 0), 2) - IFNULL(t."Considerado", 0) AS "Diferenca",
           IFNULL(t."Considerado", 0) AS "Adiantamentos", IFNULL(t."Recebido", 0) AS "Recebido",
           CASE WHEN a."Status" = 'cancelado' THEN NULL
               WHEN s."Pendente" = 1 AND IFNULL(a."Frete", 0) > IFNULL(v."Frete", 0) THEN a."Frete" - IFNULL(v."Frete", 0)
               ELSE 0 END AS "FreteAEntregar"
    FROM alvo a
    INNER JOIN saldo s ON s."Contrato" = a."DocEntry"
    LEFT JOIN valor_entregue v ON v."Contrato" = a."DocEntry"
    LEFT JOIN titulos t ON t."Contrato" = a."DocEntry"
), filtrado AS (
    SELECT s.* FROM sinais s
    WHERE (:soDesbalanceados = 0 OR s."Desbalanceado" = 1)
      AND (:soPendentes = 0 OR s."Pendente" = 1)
      AND (:soVencidos = 0 OR s."Vencido" = 1)
)
SELECT c."DocEntry", c."DocNum", c."Series", c."U_orderDocEntry", c."U_cardCode", c."U_cardName", c."U_vendedor", c."U_filial",
       c."U_valorFrete", c."U_valorProdutos", c."U_Localidade", c."U_RegiaoCode", c."U_condicaoPagamento", c."U_status",
       c."U_dataCriacao", g."PymntGroup" AS "CondicaoPagamentoNome", v."SlpName" AS "SalesEmployeeName",
       p."DocNum" AS "OrderDocNum", b."BPLName" AS "Bplname",
       f."Entregue", ROUND(f."AEntregar", 2) AS "AEntregar", f."Desbalanceado", f."Vencido",
       f."TotalContrato", f."Diferenca", f."Adiantamentos", f."Recebido", ROUND(f."FreteAEntregar", 2) AS "FreteAEntregar",
       (SELECT COUNT(*) FROM filtrado) AS "Total"
FROM filtrado f
INNER JOIN "@AR_CONTRATO_FUTURO" c ON c."DocEntry" = f."DocEntry"
INNER JOIN "OSLP" v ON v."SlpCode" = c."U_vendedor"
INNER JOIN "OBPL" b ON b."BPLId" = c."U_filial"
INNER JOIN "ORDR" p ON p."DocEntry" = c."U_orderDocEntry"
LEFT JOIN "OCTG" g ON g."GroupNum" = c."U_condicaoPagamento"
WHERE :aposContrato = 0 OR f."Criado" < :aposData OR (f."Criado" = :aposData AND f."DocEntry" < :aposContrato)
ORDER BY f."Criado" DESC, f."DocEntry" DESC
LIMIT 21
