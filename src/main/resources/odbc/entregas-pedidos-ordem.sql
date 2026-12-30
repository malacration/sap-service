-- Lida pelo sap-odbc (nao pelo SQLQueries do Service Layer: la cada pagina de ~20 linhas reexecutava a consulta). :U_ORD_CARREGAMENTO = id da ordem.
-- Pedido que nao e desta ordem: ver linhas-pedidos-ordem.sql.
SELECT
    15 AS "Tipo",
    i."DocEntry",
    i."DocNum",
    i."U_faturadoOrdemCarregamento",
    l."LineNum" AS "LinhaNota",
    r."DocEntry" AS "OrdemPedidoDocEntry",
    r."LineNum" AS "OrdemPedidoLinha",
    l."Quantity" AS "Quantidade"
FROM "DLN1" l
JOIN "ODLN" i ON i."DocEntry" = l."DocEntry"
LEFT JOIN "RDR1" r ON l."BaseType" = 17 AND r."DocEntry" = l."BaseEntry" AND r."LineNum" = l."BaseLine" AND r."U_ORD_CARREGAMENTO" = :U_ORD_CARREGAMENTO
WHERE i."CANCELED" = 'N'
  AND EXISTS (
      SELECT 1 FROM "DLN1" m
      JOIN "RDR1" x ON x."DocEntry" = m."BaseEntry" AND x."LineNum" = m."BaseLine"
      JOIN "ORDR" o ON o."DocEntry" = x."DocEntry"
      WHERE m."DocEntry" = i."DocEntry"
        AND m."BaseType" = 17
        AND x."U_ORD_CARREGAMENTO" = :U_ORD_CARREGAMENTO
        AND NOT EXISTS (SELECT 1 FROM "@ORD_CARREGAMENTO" c WHERE c."DocEntry" = :U_ORD_CARREGAMENTO AND c."CreateDate" > o."UpdateDate"))
