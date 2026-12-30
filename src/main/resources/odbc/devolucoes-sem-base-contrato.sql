-- Devolucoes ativas do contrato (:contrato) sem documento base: a mercadoria voltou, mas a devolucao nao diz de qual nota.
-- "Sem base" como em notas-devolvidas-sem-base.sql (13 = nota, 203 = adiantamento), aqui conciliada ou nao.
SELECT d."DocEntry" AS "Devolucao"
FROM "ORIN" d
WHERE d."U_venda_futura" = :contrato AND d."CANCELED" = 'N'
  AND NOT EXISTS (SELECT 1 FROM "RIN1" b WHERE b."DocEntry" = d."DocEntry" AND b."BaseType" IN (13, 203))
