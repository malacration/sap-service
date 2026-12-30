-- Devolucoes (ORIN) com base na nota de entrega que ainda nao tem o VFDV (estorno da reclassificacao).
-- Do portal: a operacao parou depois de gravar a ORIN (timeout, queda). Feita no SAP: o estorno() ainda
-- nao rodou ou falhou. Nos dois casos o saldo da redutora nao bate com as devolucoes e uma nova
-- devolucao da mesma nota fica bloqueada.
SELECT
    devolucao."DocEntry" AS "DocEntry",
    devolucao."DocNum" AS "DocNum",
    devolucao."U_operacao_portal" AS "Operacao"
FROM ORIN devolucao
WHERE
    devolucao."CANCELED" = 'N'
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
            AND estorno."Memo" LIKE '%[' || TO_NVARCHAR(devolucao."U_venda_futura") || ']. NF Num ' || TO_NVARCHAR(devolucao."DocNum")
            AND estorno."StornoToTr" IS NULL
            AND NOT EXISTS (SELECT 1 FROM OJDT reverso WHERE reverso."StornoToTr" = estorno."TransId")
    )
