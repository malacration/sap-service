-- Devolucoes do contrato que a rotina ainda nao terminou (U_conciliar_automatico = 1), pela falha que for.
-- A rotina roda a cada 10 minutos: quem chama descarta as recentes por "MinutosParada".
-- Devolucao de adiantamento feita pelo portal fica com a marca 1 para sempre: a rotina a pula e nada falta nela.
SELECT
    devolucao."U_venda_futura" AS "Contrato", devolucao."BPLId" AS "Filial",
    devolucao."DocEntry" AS "DevolucaoDocEntry", devolucao."DocNum" AS "DevolucaoDocNum", devolucao."DocTotal" AS "Total",
    CASE WHEN IFNULL(devolucao."U_operacao_portal", '') = '' THEN 'SAP' ELSE 'PORTAL' END AS "Origem",
    FLOOR(SECONDS_BETWEEN(
        ADD_SECONDS(TO_TIMESTAMP(devolucao."CreateDate"), FLOOR(devolucao."CreateTS" / 10000) * 3600
            + MOD(FLOOR(devolucao."CreateTS" / 100), 100) * 60 + MOD(devolucao."CreateTS", 100)),
        CURRENT_TIMESTAMP) / 60) AS "MinutosParada"
FROM ORIN devolucao
WHERE
    devolucao."CANCELED" = 'N'
    AND devolucao."U_venda_futura" > 0
    AND devolucao."U_conciliar_automatico" = '1'
    AND devolucao."DocDate" > '20241105'
    AND NOT (IFNULL(devolucao."U_operacao_portal", '') <> '' AND EXISTS (
        SELECT 1 FROM RIN1 linha WHERE linha."DocEntry" = devolucao."DocEntry" AND linha."BaseType" = 203))
    AND (:contrato = 0 OR devolucao."U_venda_futura" = :contrato)
ORDER BY devolucao."U_venda_futura", devolucao."DocNum"
