SELECT 1 AS "Elegivel"
FROM OINV nota
WHERE nota."DocEntry" = :nota
  AND nota."CANCELED" = 'N'
  AND COALESCE(nota."U_vf_estornada", '0') <> '1'
  AND NOT EXISTS (
    SELECT 1 FROM RIN1 linha
    INNER JOIN ORIN devolucao ON devolucao."DocEntry" = linha."DocEntry"
    WHERE linha."BaseType" = 13
      AND linha."BaseEntry" = nota."DocEntry"
      AND devolucao."CANCELED" = 'N'
  )
