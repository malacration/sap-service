SELECT P."InstlmntID" AS "Parcela"
FROM "DPI6" P
WHERE P."DocEntry" = :adiantamento
  AND P."InstlmntID" = :parcela
  AND P."U_pix_consulta_final" = 'M'
