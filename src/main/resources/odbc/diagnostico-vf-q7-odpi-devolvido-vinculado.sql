-- Q7: ODPI devolvido (ORIN base 203 nao cancelada) e ainda vinculado ao contrato. Sinal de C4;
-- com a Q3 (mesma DocDueDate do complementar) sinaliza C3.
SELECT d."U_venda_futura" AS "Contrato", d."DocEntry", d."DocNum", d."DocDueDate", d."DocTotal", d."PaidToDate",
       o."DocEntry" AS "OrinEntry", o."DocNum" AS "OrinNum", o."DocDate" AS "DataDevolucao"
FROM "ODPI" d
JOIN "RIN1" r ON r."BaseType" = 203 AND r."BaseEntry" = d."DocEntry"
JOIN "ORIN" o ON o."DocEntry" = r."DocEntry" AND o."CANCELED" = 'N'
WHERE d."U_venda_futura" IS NOT NULL
  AND (:contrato = 0 OR d."U_venda_futura" = :contrato)
ORDER BY 1, 2
