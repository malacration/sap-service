-- Lancamentos contabeis ainda validos com a mesma referencia, codigo, memo e filial.
--
-- Usada para reconhecer um lancamento gravado antes (ajuste do spread, ganho de sobra de versao antiga).
-- A referencia e um DocNum, que se repete entre series e filiais: por isso o memo e a filial entram.
--
-- Lancamento estornado nao conta, nem o proprio estorno ("StornoToTr" preenchido).
SELECT
    lancamento."TransId" AS "TransId"
FROM OJDT lancamento
WHERE
    lancamento."Ref1" = :referencia
    AND lancamento."TransCode" = :codigo
    AND lancamento."Memo" = :memo
    AND lancamento."StornoToTr" IS NULL
    AND NOT EXISTS (
        SELECT 1 FROM OJDT estorno WHERE estorno."StornoToTr" = lancamento."TransId"
    )
    AND EXISTS (
        SELECT 1 FROM JDT1 partida
        WHERE partida."TransId" = lancamento."TransId" AND partida."BPLId" = :filial
    )
ORDER BY lancamento."TransId"
