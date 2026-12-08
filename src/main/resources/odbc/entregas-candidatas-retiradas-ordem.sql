SELECT
    d."DocEntry",
    d."DocDate",
    IFNULL(d."U_faturadoOrdemCarregamento", 0) AS "Vinculo",
    IFNULL(l."BaseType", -1) AS "TipoBase",
    IFNULL(l."BaseEntry", -1) AS "Fatura",
    IFNULL(l."BaseLine", -1) AS "FaturaLinha",
    l."Quantity" AS "Quantidade"
FROM "DLN1" l
JOIN "ODLN" d ON d."DocEntry" = l."DocEntry"
WHERE d."CANCELED" = 'N'
  AND IFNULL(d."U_faturadoOrdemCarregamento", 0) IN (0, :U_ORD_CARREGAMENTO)
  AND EXISTS (
      SELECT 1 FROM "DLN1" m
      JOIN "@ORD_CRG_LINHA" r ON r."U_docEntryFatura" = m."BaseEntry" AND r."U_baseLine" = m."BaseLine" AND r."U_baseType" = 13
      WHERE m."DocEntry" = d."DocEntry"
        AND m."BaseType" = 13
        AND r."DocEntry" = :U_ORD_CARREGAMENTO)
