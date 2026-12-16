-- Q9: item com entrega liquida (notas de entrega - devolucoes que nao sao de adiantamento) maior
-- que a quantidade contratada. Sinal de C7.
WITH contratado AS (
  SELECT "DocEntry" AS "Contrato", "U_itemCode" AS "Item", SUM("U_quantity") AS "Qtd" FROM "@AR_CF_LINHA" GROUP BY "DocEntry", "U_itemCode"
), entregue AS (
  SELECT n."U_venda_futura" AS "Contrato", l."ItemCode" AS "Item", SUM(l."Quantity") AS "Qtd"
  FROM "OINV" n JOIN "INV1" l ON l."DocEntry" = n."DocEntry"
  WHERE n."CANCELED" = 'N' AND n."U_venda_futura" IS NOT NULL AND IFNULL(n."U_entrega_vf", '0') = '1'
    AND (:contrato = 0 OR n."U_venda_futura" = :contrato)
  GROUP BY n."U_venda_futura", l."ItemCode"
), devolvido AS (
  SELECT n."U_venda_futura" AS "Contrato", l."ItemCode" AS "Item", SUM(l."Quantity") AS "Qtd"
  FROM "ORIN" n JOIN "RIN1" l ON l."DocEntry" = n."DocEntry"
  WHERE n."CANCELED" = 'N' AND n."U_venda_futura" IS NOT NULL
    AND (:contrato = 0 OR n."U_venda_futura" = :contrato)
    AND NOT EXISTS (SELECT 1 FROM "RIN1" a WHERE a."DocEntry" = n."DocEntry" AND a."BaseType" = 203)
  GROUP BY n."U_venda_futura", l."ItemCode"
)
SELECT e."Contrato", e."Item", IFNULL(c."Qtd", 0) AS "Contratado", e."Qtd" AS "Entregue", IFNULL(d."Qtd", 0) AS "Devolvido"
FROM entregue e
LEFT JOIN contratado c ON c."Contrato" = e."Contrato" AND c."Item" = e."Item"
LEFT JOIN devolvido d ON d."Contrato" = e."Contrato" AND d."Item" = e."Item"
WHERE e."Qtd" - IFNULL(d."Qtd", 0) > IFNULL(c."Qtd", 0) + 0.0001
ORDER BY 1, 2
