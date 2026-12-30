-- Correcao de adiantamento apropriado na nota errada (PassoCliente): o que ja foi feito no cliente SAP e o que falta.
--   HOJE; CANCELAMENTO da :conciliacao, com a data informada; TRANSFERENCIA = vencimento do lancamento :transferencia, que o
--   estorno repete; ESTORNO dela, com a data; INICIO/FIM_VENCIMENTO = vencimentos aceitos no periodo de hoje ("Nome" = periodo);
--   LANCAMENTO = estorno, cancelamento da :apropriacao errada e apropriacao ativa da :nota; EFEITO = saldo deles por conta;
--   FILIAL_BLOQUEADA = a contabilidade bloqueou o mes de hoje na filial da :nota (SBO_SP_VALIDACAO_BLOQUEIO_PERIODO_CONTABIL).
WITH
lancamento AS (
    SELECT j."TransId" FROM OJDT j WHERE j."StornoToTr" = :transferencia
    UNION
    SELECT c."TransId" FROM OINV c
    WHERE c."CANCELED" = 'C' AND EXISTS (SELECT 1 FROM INV1 l WHERE l."DocEntry" = c."DocEntry" AND l."BaseType" = 13 AND l."BaseEntry" = :apropriacao)
    UNION
    SELECT a."TransId" FROM OINV a
    WHERE a."U_TX_DocEntryRef" = :nota AND a."CANCELED" = 'N' AND EXISTS (SELECT 1 FROM INV9 s WHERE s."DocEntry" = a."DocEntry")
)
SELECT 'HOJE' AS "Tipo", NULL AS "Numero", TO_NVARCHAR(CURRENT_DATE, 'YYYY-MM-DD') AS "Data", NULL AS "Nome", NULL AS "Valor" FROM DUMMY
UNION ALL
SELECT 'CANCELAMENTO', o."ReconNum", TO_NVARCHAR(o."ReconDate", 'YYYY-MM-DD'), NULL, NULL FROM OITR o
WHERE o."CancelAbs" = :conciliacao AND o."Canceled" = 'C'
UNION ALL
SELECT 'TRANSFERENCIA', j."TransId", TO_NVARCHAR(j."DueDate", 'YYYY-MM-DD'), NULL, NULL FROM OJDT j WHERE j."TransId" = :transferencia
UNION ALL
SELECT 'ESTORNO', j."TransId", TO_NVARCHAR(j."RefDate", 'YYYY-MM-DD'), NULL, NULL FROM OJDT j WHERE j."StornoToTr" = :transferencia
UNION ALL
SELECT 'INICIO_VENCIMENTO', f."AbsEntry", TO_NVARCHAR(f."F_DueDate", 'YYYY-MM-DD'), f."Code", NULL FROM OFPR f
WHERE f."F_RefDate" <= CURRENT_DATE AND f."T_RefDate" >= CURRENT_DATE
UNION ALL
SELECT 'FIM_VENCIMENTO', f."AbsEntry", TO_NVARCHAR(f."T_DueDate", 'YYYY-MM-DD'), f."Code", NULL FROM OFPR f
WHERE f."F_RefDate" <= CURRENT_DATE AND f."T_RefDate" >= CURRENT_DATE
UNION ALL
SELECT 'LANCAMENTO', x."TransId", NULL, NULL, NULL FROM lancamento x
UNION ALL
SELECT 'EFEITO', NULL, NULL, l."Account", SUM(l."Debit" - l."Credit") FROM JDT1 l
WHERE l."TransId" IN (SELECT x."TransId" FROM lancamento x) GROUP BY l."Account"
UNION ALL
SELECT 'FILIAL_BLOQUEADA', p."DocEntry", NULL, NULL, NULL FROM "@RO_PERIODO_CONTABIL" p
INNER JOIN OINV n ON n."BPLId" = p."U_Empresa" AND n."DocEntry" = :nota
WHERE p."U_Ano" = YEAR(CURRENT_DATE) AND p."U_Mes" = MONTH(CURRENT_DATE) AND p."U_Status" = '1'
