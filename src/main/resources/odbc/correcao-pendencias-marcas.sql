-- Marcas das correcoes ja aplicadas (:codigos). A marca e a linha do historico do contrato gravada no MESMO changeset da
-- correcao: existe se e somente se os lancamentos existem. A linha
-- CORRECAO-OK-... entra depois, quando a correcao terminou. "Lancamento" = estorno que a correcao lancou (Ref2 = codigo).
SELECT e."Code" AS "Codigo", NULL AS "Lancamento" FROM "@AR_CF_EVENTO" e WHERE e."Code" IN (:codigos)
UNION ALL
SELECT j."Ref2", j."TransId" FROM OJDT j
WHERE j."Ref2" IN (:codigos) AND j."StornoToTr" IS NULL
    AND NOT EXISTS (SELECT 1 FROM OJDT r WHERE r."StornoToTr" = j."TransId")
