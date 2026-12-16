-- Q4: Incoterms do pedido de origem x frete do contrato (retirada com frete, entrega sem frete,
-- Incoterms vazio). Tambem e a base do preenchimento manual de U_tipoFrete em contrato antigo.
SELECT c."DocEntry" AS "Contrato", c."U_filial", c."U_status", c."U_valorFrete", c."U_Localidade", t."Incoterms",
       c."U_tipoFrete",
       CASE WHEN t."Incoterms" = 9 THEN 'RETIRADA' WHEN t."Incoterms" IS NULL THEN 'INDEFINIDO' ELSE 'ENTREGA' END AS "Tipo"
FROM "@AR_CONTRATO_FUTURO" c
LEFT JOIN "RDR12" t ON t."DocEntry" = c."U_orderDocEntry"
WHERE (:contrato = 0 OR c."DocEntry" = :contrato)
  AND ((t."Incoterms" = 9 AND c."U_valorFrete" <> 0)
    OR (IFNULL(t."Incoterms", -1) <> 9 AND c."U_valorFrete" = 0))
ORDER BY 6, 1
