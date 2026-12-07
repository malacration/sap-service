SELECT r."DocEntry", r."LineNum", r."Quantity"
FROM "RDR1" r
JOIN "ORDR" o ON o."DocEntry" = r."DocEntry"
WHERE r."U_ORD_CARREGAMENTO" = :U_ORD_CARREGAMENTO
AND o."CANCELED" = 'N'
