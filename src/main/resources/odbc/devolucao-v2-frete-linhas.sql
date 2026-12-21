SELECT X."LineNum", SUM(X."LineTotal") AS "Frete"
FROM INV13 X
WHERE X."DocEntry" = :nota
GROUP BY X."LineNum"
