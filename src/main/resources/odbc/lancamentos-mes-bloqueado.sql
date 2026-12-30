-- Lancamentos (:lancamentos) de mes bloqueado: o SAP recusa mudar qualquer coisa neles (-4013, "Posting period locked"). Os
-- status C e N aceitam. Conciliar o lancamento, cancelar a apropriacao ou mudar nota, devolucao e adiantamento antigos o SAP
-- aceita mesmo com o mes bloqueado (provado na homologacao em 2026-12-29).
SELECT j."TransId" AS "TransId"
FROM "OJDT" j
JOIN "OFPR" f ON f."AbsEntry" = j."FinncPriod" AND f."PeriodStat" = 'Y'
WHERE j."TransId" IN (:lancamentos)
