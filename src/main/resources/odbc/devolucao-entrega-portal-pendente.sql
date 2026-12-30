-- Devolucoes da nota :nota (contrato :contrato) emitidas pelo portal que ainda nao terminaram: a operacao so troca a marca
-- U_conciliar_automatico para 0 no ultimo passo.
SELECT devolucao."DocEntry" AS "DocEntry", devolucao."DocNum" AS "DocNum", devolucao."BPLId" AS "Filial",
    devolucao."U_operacao_portal" AS "Operacao"
FROM ORIN devolucao
WHERE devolucao."CANCELED" = 'N'
    AND devolucao."U_conciliar_automatico" = '1'
    AND devolucao."U_venda_futura" = :contrato
    AND devolucao."U_operacao_portal" LIKE 'devolucao-entrega:%'
    AND EXISTS (
        SELECT 1 FROM RIN1 base
        WHERE base."DocEntry" = devolucao."DocEntry" AND base."BaseType" = 13 AND base."BaseEntry" = :nota
    )
ORDER BY devolucao."DocEntry"
