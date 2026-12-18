-- Q8: ODPI com pagamento que foi devolvido. Sinal de C6. Sem filtro de vinculo: a troca zera o
-- U_venda_futura do ODPI devolvido, entao o filtro por contrato so pega o que continuou vinculado.
SELECT d."DocEntry", d."DocNum", d."DocTotal", d."PaidToDate", d."U_venda_futura" AS "Contrato",
       o."DocEntry" AS "OrinEntry", o."DocNum" AS "OrinNum", o."DocDate" AS "DataDevolucao"
FROM "ODPI" d
JOIN "RIN1" r ON r."BaseType" = 203 AND r."BaseEntry" = d."DocEntry"
JOIN "ORIN" o ON o."DocEntry" = r."DocEntry" AND o."CANCELED" = 'N'
WHERE IFNULL(d."PaidToDate", 0) > 0
  AND (:contrato = 0 OR d."U_venda_futura" = :contrato)
ORDER BY 8 DESC
