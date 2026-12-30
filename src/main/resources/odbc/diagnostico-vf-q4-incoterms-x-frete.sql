-- Q4: Incoterms do pedido de origem x frete do contrato (retirada com frete, entrega sem frete,
-- Incoterms vazio ou desconhecido). Tambem e a base do preenchimento manual de U_tipoFrete em
-- contrato antigo.
--
-- RDR12.Incoterms e NVARCHAR e tem lixo antigo ('9d', '9,', 'O', '00', '01', '99'): compara como
-- texto, depois do TRIM, com a mesma regra do TipoFrete.doIncoterms. '9' = RETIRADA; um digito de
-- '0' a '8' = ENTREGA; vazio ou qualquer outro valor = INDEFINIDO (a troca recusa).
--
-- Nao le c."U_tipoFrete": o campo pode ainda nao existir no banco (HANA 260) e a classificacao vem
-- do pedido de qualquer jeito.
SELECT x."Contrato", x."U_filial", x."U_status", x."U_valorFrete", x."U_Localidade", x."Incoterms", x."Tipo"
FROM (
    SELECT c."DocEntry" AS "Contrato", c."U_filial", c."U_status", c."U_valorFrete", c."U_Localidade",
           t."Incoterms",
           CASE WHEN TRIM(t."Incoterms") = '9' THEN 'RETIRADA'
                WHEN TRIM(t."Incoterms") IN ('0', '1', '2', '3', '4', '5', '6', '7', '8') THEN 'ENTREGA'
                ELSE 'INDEFINIDO' END AS "Tipo"
    FROM "@AR_CONTRATO_FUTURO" c
    LEFT JOIN "RDR12" t ON t."DocEntry" = c."U_orderDocEntry"
    WHERE (:contrato = 0 OR c."DocEntry" = :contrato)
) x
WHERE (x."Tipo" = 'RETIRADA' AND x."U_valorFrete" <> 0)
   OR (x."Tipo" = 'ENTREGA' AND x."U_valorFrete" = 0)
   OR x."Tipo" = 'INDEFINIDO'
ORDER BY x."Incoterms", x."Contrato"
