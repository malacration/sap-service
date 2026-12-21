SELECT B."ItemCode", B."BatchNum", COUNT(DISTINCT T."AbsEntry") AS "Identidades"
FROM (SELECT DISTINCT M."ItemCode", M."BatchNum" FROM IBT1 M WHERE M."BaseType" = 13 AND M."BaseEntry" = :nota) B
LEFT JOIN OBTN T ON T."ItemCode" = B."ItemCode" AND T."DistNumber" = B."BatchNum"
GROUP BY B."ItemCode", B."BatchNum"
