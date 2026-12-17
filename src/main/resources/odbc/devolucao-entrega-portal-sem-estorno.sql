-- Devolucoes (ORIN) emitidas pelo portal com base na nota de entrega que ainda nao tem o VFDV (estorno
-- da reclassificacao). A operacao parou depois de gravar a ORIN (timeout, queda): uma nova devolucao
-- da mesma nota fica bloqueada ate a operacao pendente ser repetida com a mesma confirmacao.
SELECT
    devolucao."DocEntry" AS "DocEntry",
    devolucao."DocNum" AS "DocNum",
    devolucao."U_operacao_portal" AS "Operacao"
FROM ORIN devolucao
WHERE
    devolucao."CANCELED" = 'N'
    AND devolucao."U_operacao_portal" IS NOT NULL
    AND EXISTS (
        SELECT 1 FROM RIN1 base
        WHERE base."DocEntry" = devolucao."DocEntry"
            AND base."BaseType" = 13
            AND base."BaseEntry" = :nota
    )
    AND NOT EXISTS (
        SELECT 1 FROM OJDT estorno
        WHERE estorno."Ref1" = TO_NVARCHAR(devolucao."DocNum")
            AND estorno."TransCode" = 'VFDV'
            AND estorno."Memo" LIKE '%NF Num ' || TO_NVARCHAR(devolucao."DocNum")
            AND estorno."StornoToTr" IS NULL
            AND NOT EXISTS (SELECT 1 FROM OJDT reverso WHERE reverso."StornoToTr" = estorno."TransId")
    )
