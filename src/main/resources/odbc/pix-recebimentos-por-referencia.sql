SELECT DISTINCT P."Canceled" AS "Cancelado"
FROM "ORCT" P
WHERE P."U_pix_reference" IN (:referencia, :transacao)
