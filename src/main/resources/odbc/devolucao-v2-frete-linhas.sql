SELECT X."LineNum", SUM(X."LineTotal") AS "Frete"
FROM (
    SELECT "LineNum", "LineTotal" FROM INV13 WHERE "DocEntry" = :nota
    UNION ALL
    SELECT "LineNum", "LineTotal" FROM INV2 WHERE "DocEntry" = :nota
) X
GROUP BY X."LineNum"
