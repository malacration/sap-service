-- Adiantamentos do contrato que valem: nao cancelados e sem devolucao, pagos ou nao.
SELECT IFNULL(SUM(p."DocTotal"), 0) AS "Adiantado"
FROM ODPI p
WHERE p."U_venda_futura" = :contrato AND p."CANCELED" = 'N'
    AND NOT EXISTS (
        SELECT 1 FROM RIN1 linha
        INNER JOIN ORIN devolucao ON devolucao."DocEntry" = linha."DocEntry" AND devolucao."CANCELED" = 'N'
        WHERE linha."BaseType" = 203 AND linha."BaseEntry" = p."DocEntry"
    )
