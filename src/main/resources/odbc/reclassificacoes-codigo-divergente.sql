-- Reclassificacoes de entrega ativas cujo rotulo no SAP nao e o codigo que vale (trecho/codigo-reclassificacao.sql): as de
-- mes bloqueado, em que o SAP nao deixa trocar o TransCode. Para quem le o lancamento pelo Service Layer, que so tem o rotulo.
--   "Aberta" = S enquanto o debito da conta redutora estiver em aberto.
SELECT r."TransId" AS "TransId", r."Codigo" AS "Codigo", r."Aberta" AS "Aberta"
FROM (
    SELECT j."TransId", j."TransCode",
        {{codigo-reclassificacao:j}} AS "Codigo",
        CASE WHEN EXISTS (SELECT 1 FROM "JDT1" l WHERE l."TransId" = j."TransId" AND l."BalDueDeb" > 0) THEN 'S' ELSE 'N' END AS "Aberta"
    FROM "OJDT" j
    WHERE j."TransCode" IN ('VFET', 'VFEC') AND j."StornoToTr" IS NULL
        AND NOT EXISTS (SELECT 1 FROM "OJDT" e WHERE e."StornoToTr" = j."TransId")
) r
WHERE r."Codigo" <> r."TransCode"
