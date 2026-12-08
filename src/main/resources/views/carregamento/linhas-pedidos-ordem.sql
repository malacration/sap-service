SELECT r."DocEntry", o."DocNum", o."CardCode", o."CardName", r."LineNum", r."ItemCode", r."WhsCode", r."Quantity", r."LineStatus"
FROM "RDR1" r
JOIN "ORDR" o ON o."DocEntry" = r."DocEntry"
WHERE r."U_ORD_CARREGAMENTO" = :U_ORD_CARREGAMENTO
AND o."CANCELED" = 'N'
AND NOT (r."LineStatus" = 'C' AND IFNULL(r."TargetType", -1) = -1 AND IFNULL(r."TrgetEntry", -1) = -1)
