-- Frete de linha ja devolvido, pela despesa de origem (BaseGroup = INV2.GroupNum; -1 = sem vinculo).
SELECT L."BaseLine", E."BaseGroup", SUM(E."LineTotal") AS "Devolvido"
FROM RIN2 E
JOIN RIN1 L ON L."DocEntry" = E."DocEntry" AND L."LineNum" = E."LineNum"
JOIN ORIN R ON R."DocEntry" = E."DocEntry"
WHERE L."BaseType" = 13 AND L."BaseEntry" = :nota AND R."CANCELED" = 'N' AND E."LineTotal" <> 0
GROUP BY L."BaseLine", E."BaseGroup"
