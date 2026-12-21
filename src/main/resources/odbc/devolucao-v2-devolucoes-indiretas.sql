SELECT 'ORIN' AS "Tipo", O."DocEntry", O."DocNum", R."LineNum", R."ItemCode", R."BaseType", R."BaseEntry"
FROM OINV I
JOIN ORIN O ON O."CardCode" = I."CardCode" AND O."CANCELED" = 'N' AND O."DocDate" >= I."DocDate"
JOIN RIN1 R ON R."DocEntry" = O."DocEntry"
WHERE I."DocEntry" = :nota
  AND R."ItemCode" IN (SELECT L."ItemCode" FROM INV1 L WHERE L."DocEntry" = :nota)
  AND (R."BaseEntry" IS NULL OR COALESCE(R."BaseType", -1) NOT IN (13, 15, 16))
UNION ALL
SELECT 'ORDN', O."DocEntry", O."DocNum", R."LineNum", R."ItemCode", R."BaseType", R."BaseEntry"
FROM OINV I
JOIN ORDN O ON O."CardCode" = I."CardCode" AND O."CANCELED" = 'N' AND O."DocDate" >= I."DocDate"
JOIN RDN1 R ON R."DocEntry" = O."DocEntry"
WHERE I."DocEntry" = :nota
  AND R."ItemCode" IN (SELECT L."ItemCode" FROM INV1 L WHERE L."DocEntry" = :nota)
  AND (R."BaseEntry" IS NULL OR COALESCE(R."BaseType", -1) NOT IN (13, 15, 16))
