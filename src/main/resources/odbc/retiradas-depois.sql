-- Cotacoes de retirada nao canceladas do contrato (:contrato) criadas depois da cotacao :cotacao, com a quantidade de cada item.
SELECT c."DocEntry", l."ItemCode" AS "Item", SUM(l."Quantity") AS "Quantidade"
FROM "OQUT" c
INNER JOIN "QUT1" l ON l."DocEntry" = c."DocEntry"
WHERE c."U_venda_futura" = :contrato AND c."DocEntry" > :cotacao AND c."CANCELED" = 'N'
GROUP BY c."DocEntry", l."ItemCode"
ORDER BY c."DocEntry"
