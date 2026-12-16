-- Q6: boleto residual da troca com vencimento posterior ao do boleto vencido que substituiu
-- (heuristica: devolucao no mesmo dia e mesmo cliente). Sinal de C2. O CardCode so entra no join.
SELECT novo."U_venda_futura" AS "Contrato", novo."DocEntry" AS "NovoEntry", novo."DocNum" AS "NovoNum",
       novo."DocDate", novo."DocDueDate" AS "VencNovo",
       velho."DocEntry" AS "CanceladoEntry", velho."DocNum" AS "CanceladoNum", velho."DocDueDate" AS "VencOriginal", velho."DocTotal"
FROM "ODPI" novo
JOIN "ORIN" o ON o."CardCode" = novo."CardCode" AND o."DocDate" = novo."DocDate" AND o."CANCELED" = 'N'
JOIN "RIN1" r ON r."DocEntry" = o."DocEntry" AND r."BaseType" = 203
JOIN "ODPI" velho ON velho."DocEntry" = r."BaseEntry"
WHERE novo."U_venda_futura" IS NOT NULL AND novo."CANCELED" = 'N'
  AND (:contrato = 0 OR novo."U_venda_futura" = :contrato)
  AND velho."U_venda_futura" IS NULL
  AND velho."DocDueDate" < novo."DocDate"
  AND novo."DocDueDate" > velho."DocDueDate"
ORDER BY 1, 4
