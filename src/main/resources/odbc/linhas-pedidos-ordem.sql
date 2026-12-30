-- Lida pelo sap-odbc (nao pelo SQLQueries do Service Layer: la cada pagina de ~20 linhas reexecutava a consulta). :U_ORD_CARREGAMENTO = id da ordem.
-- Pedido alterado pela ultima vez antes de a ordem existir nao e dela: vincular altera o pedido. E um numero digitado no SAP que depois virou
-- ordem (o pedido 64534, de 2025, tem os numeros 39 e 70).
SELECT r."DocEntry", o."DocNum", o."CardCode", o."CardName", r."LineNum", r."ItemCode", r."WhsCode", r."Quantity", r."LineStatus", o."DocStatus"
FROM "RDR1" r
JOIN "ORDR" o ON o."DocEntry" = r."DocEntry"
WHERE r."U_ORD_CARREGAMENTO" = :U_ORD_CARREGAMENTO
AND NOT EXISTS (SELECT 1 FROM "@ORD_CARREGAMENTO" c WHERE c."DocEntry" = :U_ORD_CARREGAMENTO AND c."CreateDate" > o."UpdateDate")
AND o."CANCELED" = 'N'
AND NOT (r."LineStatus" = 'C' AND IFNULL(r."TargetType", -1) = -1)
