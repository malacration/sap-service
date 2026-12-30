-- Parcelas com PIX gerado destes adiantamentos do contrato, vencido ou nao: a validade e conferida por quem le.
SELECT D."DocEntry", D."DocNum", I."U_pix_reference", I."U_pix_consultar_ate", I."U_pix_due_date"
FROM "ODPI" D
INNER JOIN "DPI6" I ON I."DocEntry" = D."DocEntry"
WHERE D."U_venda_futura" = :contrato AND D."DocEntry" IN (:docEntries) AND IFNULL(I."U_pix_reference", '') <> ''
ORDER BY D."DocNum", I."InstlmntID"
