-- Reclassificacoes de entrega (VFET, ou VFEC depois de conciliada) que nao valem mais: as estornadas e os proprios estornos.
-- :referencias = DocNum das notas.
SELECT j."TransId"
FROM "OJDT" j
WHERE j."Ref1" IN (:referencias) AND j."TransCode" IN ('VFET', 'VFEC')
  AND (j."StornoToTr" IS NOT NULL OR EXISTS (SELECT 1 FROM "OJDT" e WHERE e."StornoToTr" = j."TransId"))
