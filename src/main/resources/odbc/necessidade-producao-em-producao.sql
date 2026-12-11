-- O que compoe a coluna Em producao de um produto: uma linha por ordem de producao planejada (P) ou
-- liberada (R), de producao ou especial. Mesma conta da CTE EM_PRODUCAO de necessidade-producao.sql,
-- na unidade de estoque. Quantidade = planejado; Entregue = produzido + rejeitado; Saldo = o que falta.
--
-- Binds:
--   :itemCode    produto
--   :depositos   depositos escolhidos (deposito da ordem), sem os excluidos por configuracao
SELECT
    'ORDEM_PRODUCAO'                                     AS "Tipo",
    ordem."DocEntry"                                     AS "DocEntry",
    ordem."DocNum"                                       AS "DocNum",
    TO_VARCHAR(ordem."PostDate", 'YYYY-MM-DD')           AS "Data",
    TO_VARCHAR(ordem."DueDate", 'YYYY-MM-DD')            AS "Previsao",
    CAST(NULL AS NVARCHAR(15))                           AS "CardCode",
    CAST(NULL AS NVARCHAR(100))                          AS "CardName",
    IFNULL(deposito."BPLid", 0)                          AS "BPLId",
    filial."BPLName"                                     AS "BPLName",
    ordem."Warehouse"                                    AS "Deposito",
    CAST(NULL AS NVARCHAR(155))                          AS "Vendedor",
    CAST(NULL AS INTEGER)                                AS "ContratoVendaFutura",
    ordem."PlannedQty"                                   AS "Quantidade",
    ordem."CmpltQty" + ordem."RjctQty"                   AS "Entregue",
    0                                                    AS "EmPedido",
    GREATEST(ordem."PlannedQty" - ordem."CmpltQty" - ordem."RjctQty", 0) AS "Saldo"
FROM OWOR ordem
LEFT JOIN OWHS deposito ON deposito."WhsCode" = ordem."Warehouse"
LEFT JOIN OBPL filial ON filial."BPLId" = deposito."BPLid"
WHERE
    ordem."Status" IN ('P', 'R')
    AND ordem."Type" IN ('S', 'P')
    AND ordem."Warehouse" IN (:depositos)
    AND ordem."ItemCode" = :itemCode
    AND GREATEST(ordem."PlannedQty" - ordem."CmpltQty" - ordem."RjctQty", 0) > 0
ORDER BY ordem."DueDate", ordem."DocNum"
