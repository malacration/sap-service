-- Q3: ODPIs emitidos depois do primeiro do contrato (candidatos a "gerado pela troca"). Contexto de C1 e C3.
SELECT d."U_venda_futura" AS "Contrato", d."DocEntry", d."DocNum", d."DocDate", d."DocDueDate",
       d."DocTotal", d."PaidToDate", d."DocStatus"
FROM "ODPI" d
WHERE d."CANCELED" = 'N' AND d."U_venda_futura" IS NOT NULL
  AND (:contrato = 0 OR d."U_venda_futura" = :contrato)
  AND d."DocEntry" > (SELECT MIN(x."DocEntry") FROM "ODPI" x WHERE x."U_venda_futura" = d."U_venda_futura")
ORDER BY 1, 2
