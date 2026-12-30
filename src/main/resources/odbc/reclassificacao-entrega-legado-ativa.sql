-- Como reclassificacao-entrega-ativa.sql, para o VFET lancado antes de 2025-03-24, cujo Memo era um texto
-- fixo (sem contrato nem NF). Para nao aceitar o VFET de outra serie/filial com o mesmo DocNum, exige
-- tambem uma linha do cliente da nota no lancamento.
SELECT
    lancamento."TransId"   AS "TransId",
    {{codigo-reclassificacao:lancamento}} AS "TransCode"
FROM OJDT lancamento
WHERE
    lancamento."Ref1" = :referencia
    AND lancamento."Memo" = :memo
    AND lancamento."TransCode" IN ('VFET', 'VFEC')
    AND lancamento."StornoToTr" IS NULL
    AND EXISTS (
        SELECT 1 FROM JDT1 linha WHERE linha."TransId" = lancamento."TransId" AND linha."ShortName" = :cliente
    )
    AND NOT EXISTS (
        SELECT 1 FROM OJDT estorno WHERE estorno."StornoToTr" = lancamento."TransId"
    )
