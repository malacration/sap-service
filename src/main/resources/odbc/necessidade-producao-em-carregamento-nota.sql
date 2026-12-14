-- Parte nota de venda futura da coluna Em carregamento de um produto: retiradas de nota (simples faturamento) em
-- ordem de carregamento Aberta. Mesma conta das CTEs RETIRADA_NOTA/ALOCADO_NOTA de necessidade-producao.sql,
-- na unidade de estoque (U_qtdRetirada * NumPerMsr), uma linha por nota, deposito e ordem.
-- Uma nota pode ser dividida entre ordens: cada linha traz so o alocado a ordem (Quantidade = Saldo = alocado,
-- Entregue = 0), e a soma das colunas fecha com a celula.
--
-- Binds:
--   :itemCode     produto
--   :filiais      filiais escolhidas: a filial do pedido e a da nota
--   :utilizacoes  utilizacoes de simples faturamento (pedido delas fica de fora; a nota delas entra)
-- Separado da parte do pedido: bancos antigos tem a ordem de carregamento mas nao os campos de retirada da nota.
WITH
RETIRADA_NOTA AS (
    SELECT
        nota."DocEntry"                                         AS "DocEntry",
        linha."LineNum"                                         AS "LineNum",
        ordem."DocEntry"                                        AS "Ordem",
        linha."WhsCode"                                         AS "WhsCode",
        linha."OpenInvQty"                                      AS "Aberto",
        SUM(retirada."U_qtdRetirada" * linha."NumPerMsr")       AS "Retirado"
    FROM OINV nota
    INNER JOIN INV1 linha ON linha."DocEntry" = nota."DocEntry"
    INNER JOIN "@ORD_CRG_LINHA" retirada
        ON retirada."U_baseType" = 13
        AND retirada."U_docEntryFatura" = nota."DocEntry"
        AND retirada."U_baseLine" = linha."LineNum"
    INNER JOIN "@ORD_CARREGAMENTO" ordem ON ordem."DocEntry" = retirada."DocEntry"
    WHERE
        ordem."U_Status" = 'Aberto'
        AND nota."CANCELED" = 'N'
        AND linha."LineStatus" = 'O'
        AND linha."ItemCode" = :itemCode
        AND nota."BPLId" IN (:filiais)
        AND linha."Usage" IN (:utilizacoes)
    GROUP BY nota."DocEntry", linha."LineNum", ordem."DocEntry", linha."WhsCode", linha."OpenInvQty"
),
ALOCADO_NOTA AS (
    SELECT
        "DocEntry", "Ordem", "WhsCode",
        GREATEST(
            LEAST(SUM("Retirado") OVER (PARTITION BY "DocEntry", "LineNum" ORDER BY "Ordem"), "Aberto")
            - LEAST(SUM("Retirado") OVER (PARTITION BY "DocEntry", "LineNum" ORDER BY "Ordem") - "Retirado", "Aberto"),
            0) AS "Qtd"
    FROM RETIRADA_NOTA
)
SELECT
    'SIMPLES_FATURAMENTO'                                AS "Tipo",
    nota."DocEntry"                                      AS "DocEntry",
    nota."DocNum"                                        AS "DocNum",
    TO_VARCHAR(nota."DocDate", 'YYYY-MM-DD')             AS "Data",
    TO_VARCHAR(nota."DocDueDate", 'YYYY-MM-DD')          AS "Previsao",
    nota."CardCode"                                      AS "CardCode",
    nota."CardName"                                      AS "CardName",
    IFNULL(nota."BPLId", 0)                              AS "BPLId",
    nota."BPLName"                                       AS "BPLName",
    alocado."WhsCode"                                    AS "Deposito",
    vendedor."SlpName"                                   AS "Vendedor",
    nota."U_venda_futura"                                AS "ContratoVendaFutura",
    alocado."Ordem"                                      AS "OrdemCarregamento",
    SUM(alocado."Qtd")                                   AS "Quantidade",
    0                                                    AS "Entregue",
    0                                                    AS "EmPedido",
    SUM(alocado."Qtd")                                   AS "Saldo"
FROM ALOCADO_NOTA alocado
INNER JOIN OINV nota ON nota."DocEntry" = alocado."DocEntry"
LEFT JOIN OSLP vendedor ON vendedor."SlpCode" = nota."SlpCode"
WHERE alocado."Qtd" > 0
GROUP BY
    nota."DocEntry", nota."DocNum", nota."DocDate", nota."DocDueDate", nota."CardCode",
    nota."CardName", nota."BPLId", nota."BPLName", vendedor."SlpName", nota."U_venda_futura",
    alocado."WhsCode", alocado."Ordem"

ORDER BY nota."DocDueDate", nota."DocNum"
