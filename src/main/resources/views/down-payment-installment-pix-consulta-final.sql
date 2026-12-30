SELECT
    inst."DocEntry" AS "DocEntry",
    inst."InstlmntID" AS "InstallmentId",
    dpi."U_venda_futura" AS "Contrato"
FROM
    DPI6 inst
    INNER JOIN ODPI dpi ON dpi."DocEntry" = inst."DocEntry"
WHERE
    dpi."CANCELED" = 'N'
    AND dpi."DocStatus" = 'O'
    AND dpi."U_venda_futura" > 0
    AND inst."Status" = 'O'
    AND inst."U_pix_reference" IS NOT NULL
    AND inst."U_pix_reference" <> ''
    AND inst."U_pix_consultar_ate" < :now
    AND (inst."U_pix_consulta_final" IS NULL
        OR inst."U_pix_consulta_final" IN ('', 'P')
        OR (inst."U_pix_consulta_final" <> 'C' AND inst."U_pix_consulta_final" <> 'M'
             AND inst."U_pix_proxima_consulta_em" <= :now))
    AND (inst."DocEntry" > :doc OR (inst."DocEntry" = :doc AND inst."InstlmntID" > :parcela))
ORDER BY
    inst."DocEntry", inst."InstlmntID"
