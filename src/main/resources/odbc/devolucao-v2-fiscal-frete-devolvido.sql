-- Frete ja devolvido em devolucoes desta nota (uma linha, sempre).
SELECT COALESCE(SUM(E."LineTotal"), 0) AS "Lancado",
       COALESCE(SUM(COALESCE(NULLIF(E."U_frete_negociado", 0), E."LineTotal")), 0) AS "Negociado"
FROM RIN3 E
JOIN ORIN R ON R."DocEntry" = E."DocEntry"
WHERE E."ExpnsCode" = 1 AND R."CANCELED" = 'N'
  AND EXISTS (SELECT 1 FROM RIN1 L WHERE L."DocEntry" = R."DocEntry" AND L."BaseType" = 13 AND L."BaseEntry" = :nota)
