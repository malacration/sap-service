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
WHERE l."BaseType" = 17
  AND i."CANCELED" = 'N'
  AND r."U_ORD_CARREGAMENTO" = :U_ORD_CARREGAMENTO
