-- Reclassificacoes (VFET) ainda ativas de entregas de venda futura cuja NF foi cancelada no SAP.
--
-- Cancelar a NF nao desfaz o VFET: o debito fica aberto no cliente (perna solta). O
-- ReclassificacaoEntregaVendaFuturaSchedule estorna cada linha daqui (Cancel do lancamento).
--
-- Mesma chave da reclassificacao-entrega-ativa.sql: "Ref1" = DocNum da nota e "Memo" terminando com
-- o contrato e a nota (o comeco do Memo tem acento; o LIKE no sufixo evita compara-lo).
--
-- Fica de fora: VFEC e VFET com reconciliacao ativa. Esses envolvem apropriacao/reconciliacao e
-- seguem pela tela de Sanitizacao.
SELECT
    nota."DocEntry"       AS "DocEntry",
    nota."DocNum"         AS "DocNum",
    nota."U_venda_futura" AS "Contrato",
    lancamento."TransId"  AS "TransId",
    lancamento."LocTotal" AS "Valor",
    TO_VARCHAR(lancamento."RefDate", 'YYYY-MM-DD') AS "Data"
FROM OINV nota
JOIN OJDT lancamento
    ON lancamento."Ref1" = CAST(nota."DocNum" AS NVARCHAR(20))
    AND lancamento."Memo" LIKE '%[' || CAST(nota."U_venda_futura" AS NVARCHAR(20)) || ']. NF Num ' || CAST(nota."DocNum" AS NVARCHAR(20))
    AND lancamento."TransCode" = 'VFET'
    AND lancamento."StornoToTr" IS NULL
WHERE
    nota."CANCELED" = 'Y'
    AND nota."U_venda_futura" > 0
    AND nota."U_entrega_vf" = '1'
    AND nota."BPLId" IN (:filiais)
    AND NOT EXISTS (SELECT 1 FROM OJDT estorno WHERE estorno."StornoToTr" = lancamento."TransId")
    AND NOT EXISTS (
        SELECT 1 FROM ITR1 linha
        JOIN OITR reconciliacao ON reconciliacao."ReconNum" = linha."ReconNum" AND reconciliacao."Canceled" = 'N'
        WHERE linha."TransId" = lancamento."TransId"
    )
ORDER BY nota."DocEntry"
