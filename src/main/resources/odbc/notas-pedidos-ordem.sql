-- Lida pelo sap-odbc (nao pelo SQLQueries do Service Layer: la cada pagina de ~20 linhas reexecutava a consulta). :U_ORD_CARREGAMENTO = id da ordem.
-- Pedido que nao e desta ordem: ver linhas-pedidos-ordem.sql.
SELECT
    13 AS "Tipo",
    i."DocEntry",
    i."DocNum",
    i."U_faturadoOrdemCarregamento",
    l."LineNum" AS "LinhaNota",
    l."BaseEntry" AS "PedidoDocEntry",
    l."BaseLine" AS "PedidoLinha",
    l."Quantity" AS "Quantidade"
FROM "INV1" l
JOIN "OINV" i ON i."DocEntry" = l."DocEntry"
JOIN "RDR1" r ON r."DocEntry" = l."BaseEntry" AND r."LineNum" = l."BaseLine"
JOIN "ORDR" o ON o."DocEntry" = r."DocEntry"
WHERE l."BaseType" = 17
  AND i."CANCELED" = 'N'
  AND r."U_ORD_CARREGAMENTO" = :U_ORD_CARREGAMENTO
  AND NOT EXISTS (SELECT 1 FROM "@ORD_CARREGAMENTO" c WHERE c."DocEntry" = :U_ORD_CARREGAMENTO AND c."CreateDate" > o."UpdateDate")
