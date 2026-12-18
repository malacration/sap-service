-- Q1: versoes do contrato em que o frete por unidade subiu (log @AAR + versao atual). Sinal de C1.
WITH v AS (
  SELECT h."DocEntry", h."LogInst", h."UpdateDate", h."UpdateTime", h."U_valorFrete" AS "Frete",
         (SELECT SUM(l."U_quantity") FROM "@AAR_CF_LINHA" l WHERE l."DocEntry" = h."DocEntry" AND l."LogInst" = h."LogInst") AS "Qtd"
  FROM "@AAR_CONTRATO_FUTURO" h
  WHERE (:contrato = 0 OR h."DocEntry" = :contrato)
  UNION ALL
  SELECT c."DocEntry", 2147483647, c."UpdateDate", c."UpdateTime", c."U_valorFrete",
         (SELECT SUM(l."U_quantity") FROM "@AR_CF_LINHA" l WHERE l."DocEntry" = c."DocEntry")
  FROM "@AR_CONTRATO_FUTURO" c
  WHERE (:contrato = 0 OR c."DocEntry" = :contrato)
)
SELECT a."DocEntry" AS "Contrato", a."LogInst" AS "LogAntes", b."LogInst" AS "LogDepois", b."UpdateDate", b."UpdateTime",
       a."Qtd" AS "QtdAntes", a."Frete" AS "FreteAntes", b."Qtd" AS "QtdDepois", b."Frete" AS "FreteDepois",
       ROUND(a."Frete" / NULLIF(a."Qtd", 0), 4) AS "PorUnAntes", ROUND(b."Frete" / NULLIF(b."Qtd", 0), 4) AS "PorUnDepois"
FROM v a
JOIN v b ON b."DocEntry" = a."DocEntry"
        AND b."LogInst" = (SELECT MIN(x."LogInst") FROM v x WHERE x."DocEntry" = a."DocEntry" AND x."LogInst" > a."LogInst")
WHERE a."Frete" > 0
  AND b."Frete" / NULLIF(b."Qtd", 0) > a."Frete" / NULLIF(a."Qtd", 0) + 0.01
ORDER BY a."DocEntry", a."LogInst"
