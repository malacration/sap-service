SELECT
    o."DocEntry",
    r."U_ORD_CARREGAMENTO",
    r."ItemCode",
    r."Quantity",
    r."Weight1",
    1 AS "docEntryQuantity"
FROM ORDR o
INNER JOIN RDR1 r ON o."DocEntry"= r."DocEntry"
WHERE r."U_ORD_CARREGAMENTO" = :ordCarregamento
AND o."CANCELED" = 'N'
AND NOT (r."LineStatus" = 'C' AND IFNULL(r."TargetType", -1) = -1 AND IFNULL(r."TrgetEntry", -1) = -1)
