SELECT
    COALESCE(SUM(a."DocTotal" - COALESCE(s."Sacado", 0)), 0) AS "Livre",
    COUNT(*) AS "Adiantamentos"
FROM "ODPI" a
LEFT JOIN (
    SELECT l."BaseAbs", SUM(l."DrawnSum") AS "Sacado"
    FROM "INV9" l
    INNER JOIN "OINV" n ON n."DocEntry" = l."DocEntry"
    WHERE n."CANCELED" = 'N'
      AND l."BaseAbs" IN (SELECT d."DocEntry" FROM "ODPI" d WHERE d."U_venda_futura" = :contrato)
    GROUP BY l."BaseAbs"
) s ON s."BaseAbs" = a."DocEntry"
WHERE a."U_venda_futura" = :contrato
  AND a."CardCode" = :cliente
  AND a."DocStatus" = 'C'
  AND a."CANCELED" = 'N'
  AND NOT EXISTS (
      SELECT 1
      FROM "ORIN" o
      INNER JOIN "RIN1" r ON r."DocEntry" = o."DocEntry"
      WHERE o."CANCELED" = 'N'
        AND r."BaseType" = 203
        AND r."BaseEntry" = a."DocEntry"
  )
