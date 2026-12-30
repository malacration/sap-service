-- Q2: contrato aberto com total (produtos + frete) diferente da soma dos ODPIs que valem
-- (nao cancelados e sem devolucao ORIN base 203). Contrato sem boleto aparece com diferenca = total.
-- Sinal de C1, C5 e C8.
SELECT c."DocEntry" AS "Contrato", c."U_filial", c."U_status", p."Produtos", c."U_valorFrete",
       p."Produtos" + c."U_valorFrete" AS "TotalContrato",
       IFNULL(b."Boletos", 0) AS "BoletosQueValem",
       p."Produtos" + c."U_valorFrete" - IFNULL(b."Boletos", 0) AS "Diferenca"
FROM "@AR_CONTRATO_FUTURO" c
JOIN (SELECT "DocEntry", SUM("U_precoNegociado" * "U_quantity") AS "Produtos" FROM "@AR_CF_LINHA" GROUP BY "DocEntry") p
  ON p."DocEntry" = c."DocEntry"
LEFT JOIN (
  SELECT d."U_venda_futura" AS "Contrato", SUM(d."DocTotal") AS "Boletos"
  FROM "ODPI" d
  WHERE d."CANCELED" = 'N' AND d."U_venda_futura" IS NOT NULL
    AND NOT EXISTS (SELECT 1 FROM "RIN1" r JOIN "ORIN" o ON o."DocEntry" = r."DocEntry" AND o."CANCELED" = 'N'
                    WHERE r."BaseType" = 203 AND r."BaseEntry" = d."DocEntry")
  GROUP BY d."U_venda_futura"
) b ON b."Contrato" = c."DocEntry"
WHERE c."U_status" = 'aberto'
  AND (:contrato = 0 OR c."DocEntry" = :contrato)
  AND ABS(p."Produtos" + c."U_valorFrete" - IFNULL(b."Boletos", 0)) > 0.01
ORDER BY ABS(p."Produtos" + c."U_valorFrete" - IFNULL(b."Boletos", 0)) DESC
