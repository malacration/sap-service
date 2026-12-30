-- Plano da apropriacao de uma nota de entrega de venda futura para a devolucao pelo portal
-- (PlanoApropriacao). Uma consulta so, linhas tipadas por "Origem":
--   APROPRIACAO = apropriacao ativa da nota (OINV com INV9, U_TX_DocEntryRef = nota, CANCELED = 'N');
--   SAQUE       = adiantamentos (ODPI) sacados por essas apropriacoes;
--   DEVOLUCAO   = devolucoes (ORIN nao canceladas) baseadas na nota;
--   RECON       = membros das conciliacoes MANUAIS ativas (ReconType 0) que contem a linha da conta
--                 controle (:conta) do VFET (:vfet) ou alguma linha de uma apropriacao ativa. "Papel" diz
--                 quem e o membro; OUTRO para a devolucao manual;
--   ESTORNO     = estornos manuais (com a data do dia) de lancamentos extras feitos por uma devolucao do
--                 portal anterior: AROU com Ref1 = nota e Ref2 = TransId do extra estornado;
--   LEGADO      = recredito antigo (AROU "Baixa adiantamento com devolucao" de uma apropriacao da nota, ou
--                 ODPI "Reconhecimento de adiantamento de devolucao" de uma devolucao da nota);
--   PERIODO     = situacao do periodo contabil de hoje (todo lancamento da devolucao e datado de hoje).
-- Sem nome de cliente: memo nao sai, so o papel.
WITH
nota AS (
    SELECT n."DocEntry", TO_NVARCHAR(n."DocNum") AS "DocNum", n."CardCode", n."BPLId"
    FROM OINV n WHERE n."DocEntry" = :nota
),
apropriacao AS (
    SELECT a."DocEntry", a."DocNum", a."DocDate", a."TransId", a."DocTotal", a."U_operacao_portal"
    FROM OINV a
    WHERE a."U_TX_DocEntryRef" = :nota
        AND a."CANCELED" = 'N'
        AND EXISTS (SELECT 1 FROM INV9 s WHERE s."DocEntry" = a."DocEntry")
),
devolucao AS (
    SELECT d."DocEntry", d."DocNum", d."DocTotal", d."U_operacao_portal"
    FROM ORIN d
    WHERE d."CANCELED" = 'N'
        AND EXISTS (SELECT 1 FROM RIN1 b WHERE b."DocEntry" = d."DocEntry" AND b."BaseType" = 13 AND b."BaseEntry" = :nota)
),
conciliacao AS (
    SELECT DISTINCT i."ReconNum"
    FROM ITR1 i
    INNER JOIN OITR r ON r."ReconNum" = i."ReconNum" AND r."Canceled" = 'N' AND r."ReconType" = 0
    INNER JOIN JDT1 l ON l."TransId" = i."TransId" AND l."Line_ID" = i."TransRowId"
    WHERE (i."TransId" = :vfet AND l."Account" = :conta)
        OR i."TransId" IN (SELECT "TransId" FROM apropriacao)
)
SELECT 'APROPRIACAO' AS "Origem", a."DocEntry" AS "DocEntry", TO_NVARCHAR(a."DocNum") AS "DocNum",
    TO_NVARCHAR(a."DocDate", 'YYYY-MM-DD') AS "Data", a."TransId" AS "TransId", NULL AS "Linha", NULL AS "Recon",
    a."DocTotal" AS "Valor", NULL AS "Credito", a."U_operacao_portal" AS "Texto", NULL AS "Papel", NULL AS "Adiantamento"
FROM apropriacao a
UNION ALL
SELECT 'SAQUE', s."DocEntry", TO_NVARCHAR(p."DocNum"), NULL, NULL, s."LineNum", NULL,
    s."DrawnSum", NULL, NULL, NULL, s."BaseAbs"
FROM INV9 s
INNER JOIN apropriacao a ON a."DocEntry" = s."DocEntry"
LEFT JOIN ODPI p ON p."DocEntry" = s."BaseAbs"
UNION ALL
SELECT 'DEVOLUCAO', d."DocEntry", TO_NVARCHAR(d."DocNum"), NULL, NULL, NULL, NULL,
    d."DocTotal", NULL, d."U_operacao_portal", NULL, NULL
FROM devolucao d
UNION ALL
SELECT 'RECON', i."SrcObjAbs", NULL, NULL, i."TransId", i."TransRowId", i."ReconNum",
    i."ReconSum", i."IsCredit", NULL,
    CASE
        WHEN i."TransId" = :vfet AND l."Account" = :conta THEN 'VFET'
        WHEN i."TransId" IN (SELECT "TransId" FROM apropriacao) AND l."Account" = :conta THEN 'APROPRIACAO'
        WHEN j."TransCode" = 'VFDV' AND l."Account" = :conta AND j."Ref1" IN (SELECT TO_NVARCHAR("DocNum") FROM devolucao)
            AND j."StornoToTr" IS NULL THEN 'VFDV'
        WHEN j."TransCode" = 'AROU' AND l."Account" = :conta AND j."Ref1" = (SELECT "DocNum" FROM nota)
            AND j."StornoToTr" IS NULL AND j."Memo" LIKE 'Sobra adt NF %' THEN 'SOBRA'
        WHEN j."TransCode" = 'AROU' AND l."Account" = :conta AND j."Ref1" = (SELECT "DocNum" FROM nota)
            AND j."StornoToTr" IS NULL AND j."Memo" LIKE 'Ajuste de spread na baixa manual%' THEN 'SPREAD'
        WHEN j."TransCode" = 'AROU' AND l."Account" = :conta AND j."Ref1" = (SELECT "DocNum" FROM nota)
            AND j."StornoToTr" IS NULL AND j."Memo" LIKE 'Estorno lanc %' THEN 'ESTORNO'
        ELSE 'OUTRO'
    END,
    NULL
FROM ITR1 i
INNER JOIN conciliacao c ON c."ReconNum" = i."ReconNum"
INNER JOIN OJDT j ON j."TransId" = i."TransId"
INNER JOIN JDT1 l ON l."TransId" = i."TransId" AND l."Line_ID" = i."TransRowId"
UNION ALL
SELECT 'ESTORNO', NULL, NULL, TO_NVARCHAR(j."RefDate", 'YYYY-MM-DD'), j."TransId", NULL, NULL,
    NULL, NULL, j."Ref2", NULL, NULL
FROM OJDT j
WHERE j."TransCode" = 'AROU'
    AND j."Ref1" = (SELECT "DocNum" FROM nota)
    AND j."Memo" LIKE 'Estorno lanc %'
    AND j."StornoToTr" IS NULL
    AND EXISTS (SELECT 1 FROM JDT1 l WHERE l."TransId" = j."TransId" AND l."BPLId" = (SELECT "BPLId" FROM nota)
        AND l."ShortName" = (SELECT "CardCode" FROM nota))
UNION ALL
SELECT 'LEGADO', NULL, NULL, NULL, j."TransId", NULL, NULL, NULL, NULL, NULL, 'AROU', NULL
FROM OJDT j
WHERE j."TransCode" = 'AROU'
    AND j."Memo" LIKE 'Baixa adiantamento com devolucao%'
    AND j."StornoToTr" IS NULL
    AND j."Ref1" IN (SELECT TO_NVARCHAR(a."DocNum") FROM OINV a WHERE a."U_TX_DocEntryRef" = :nota
        AND EXISTS (SELECT 1 FROM INV9 s WHERE s."DocEntry" = a."DocEntry"))
UNION ALL
SELECT 'LEGADO', p."DocEntry", TO_NVARCHAR(p."DocNum"), NULL, NULL, NULL, NULL, NULL, NULL, NULL, 'ODPI', NULL
FROM ODPI p
WHERE p."CANCELED" = 'N'
    AND p."U_TX_DocEntryRef" IN (SELECT "DocEntry" FROM devolucao)
UNION ALL
SELECT 'PERIODO', NULL, NULL, TO_NVARCHAR(CURRENT_DATE, 'YYYY-MM-DD'), NULL, NULL, NULL, NULL, NULL,
    MAX(f."PeriodStat"), NULL, NULL
FROM OFPR f
WHERE f."F_RefDate" <= CURRENT_DATE AND f."T_RefDate" >= CURRENT_DATE
