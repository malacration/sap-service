-- Q5: frete por unidade do contrato x do pedido de origem (despesa 1 = frete). Pega tambem UPDATE
-- direto sem log (C5), que a Q1 nao enxerga.
SELECT c."DocEntry" AS "Contrato", c."U_filial", c."U_status",
       ROUND(c."U_valorFrete" / NULLIF(q."Qtd", 0), 4) AS "PorUnContrato",
       ROUND(e."FretePedido" / NULLIF(o."QtdPedido", 0), 4) AS "PorUnPedido",
       c."U_valorFrete", q."Qtd", e."FretePedido", o."QtdPedido"
FROM "@AR_CONTRATO_FUTURO" c
JOIN (SELECT "DocEntry", SUM("U_quantity") AS "Qtd" FROM "@AR_CF_LINHA" GROUP BY "DocEntry") q ON q."DocEntry" = c."DocEntry"
JOIN (SELECT "DocEntry", SUM("Quantity") AS "QtdPedido" FROM "RDR1" GROUP BY "DocEntry") o ON o."DocEntry" = c."U_orderDocEntry"
LEFT JOIN (SELECT "DocEntry", SUM("LineTotal") AS "FretePedido" FROM "RDR3" WHERE "ExpnsCode" = 1 GROUP BY "DocEntry") e
  ON e."DocEntry" = c."U_orderDocEntry"
WHERE c."U_status" = 'aberto'
  AND (:contrato = 0 OR c."DocEntry" = :contrato)
  AND ABS(c."U_valorFrete" / NULLIF(q."Qtd", 0) - IFNULL(e."FretePedido", 0) / NULLIF(o."QtdPedido", 0)) > 0.01
ORDER BY 1
