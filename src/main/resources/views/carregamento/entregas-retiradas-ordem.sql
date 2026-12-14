SELECT
    d."DocEntry",
    l."LineNum" AS "LinhaEntrega",
    l."BaseEntry" AS "Fatura",
    l."BaseLine" AS "FaturaLinha",
    l."Quantity" AS "Quantidade"
FROM "DLN1" l
JOIN "ODLN" d ON d."DocEntry" = l."DocEntry"
WHERE l."BaseType" = 13
  AND d."CANCELED" = 'N'
  AND d."U_faturadoOrdemCarregamento" = :U_ORD_CARREGAMENTO
