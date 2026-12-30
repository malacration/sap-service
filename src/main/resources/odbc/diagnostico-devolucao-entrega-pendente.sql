-- Levantamento somente leitura das devolucoes de entrega de venda futura nao apropriadas que ficaram
-- sem a conciliacao NF + VFDV x VFET (o schedule criava o VFDV e nao conciliava). Caso conhecido:
-- contrato 658, filial 2. Lista para conferencia do financeiro; nada e corrigido automaticamente.
-- Nota marcada como estornada, com devolucao nao cancelada baseada nela, VFET ativo (Ref1 + Memo da
-- reclassificacao) com credito em aberto e sem apropriacao ativa.
WITH entregas AS (
    SELECT
        nota."DocEntry", nota."DocNum", nota."U_venda_futura" AS "Contrato", nota."BPLId" AS "Filial",
        nota."CardCode", nota."CtlAccount", nota."TransId" AS "TransNota"
    FROM OINV nota
    WHERE
        nota."CANCELED" = 'N'
        AND IFNULL(nota."U_entrega_vf", '0') = '1'
        AND IFNULL(nota."U_vf_estornada", 0) = 1
        AND (:contrato = 0 OR nota."U_venda_futura" = :contrato)
        AND EXISTS (
            SELECT 1 FROM RIN1 base INNER JOIN ORIN dev ON dev."DocEntry" = base."DocEntry"
            WHERE base."BaseType" = 13 AND base."BaseEntry" = nota."DocEntry" AND dev."CANCELED" = 'N'
        )
        AND NOT EXISTS (
            SELECT 1 FROM OINV aprop INNER JOIN INV9 sacado ON sacado."DocEntry" = aprop."DocEntry"
            WHERE aprop."U_TX_DocEntryRef" = nota."DocEntry" AND aprop."CANCELED" = 'N'
        )
), vfet AS (
    SELECT e."DocEntry", lanc."TransId"
    FROM entregas e
    INNER JOIN OJDT lanc ON lanc."Ref1" = TO_NVARCHAR(e."DocNum")
        AND lanc."TransCode" IN ('VFET', 'VFEC')
        AND {{codigo-reclassificacao:lanc}} = 'VFET'
        AND lanc."Memo" LIKE 'Reclassifica% entrega. Mercadoria venda futura [' || TO_NVARCHAR(e."Contrato") || ']. NF Num ' || TO_NVARCHAR(e."DocNum")
        AND lanc."StornoToTr" IS NULL
        AND NOT EXISTS (SELECT 1 FROM OJDT rev WHERE rev."StornoToTr" = lanc."TransId")
)
SELECT
    e."Contrato", e."Filial", e."DocEntry" AS "NotaDocEntry", e."DocNum" AS "NotaDocNum",
    v."TransId" AS "VfetTransId",
    (SELECT IFNULL(SUM(l."BalDueDeb"), 0) FROM JDT1 l
        WHERE l."TransId" = e."TransNota" AND l."ShortName" = e."CardCode" AND l."Account" = e."CtlAccount") AS "SaldoNota",
    (SELECT IFNULL(SUM(l."BalDueCred"), 0) FROM JDT1 l
        WHERE l."TransId" = v."TransId" AND l."ShortName" = e."CardCode" AND l."Account" = e."CtlAccount") AS "SaldoVfet",
    (SELECT IFNULL(SUM(l."BalDueDeb"), 0)
        FROM ORIN dev
        INNER JOIN OJDT est ON est."Ref1" = TO_NVARCHAR(dev."DocNum") AND est."TransCode" = 'VFDV'
            AND est."Memo" LIKE '%NF Num ' || TO_NVARCHAR(dev."DocNum") AND est."StornoToTr" IS NULL
        INNER JOIN JDT1 l ON l."TransId" = est."TransId"
        WHERE dev."CANCELED" = 'N' AND dev."CardCode" = e."CardCode"
            AND EXISTS (SELECT 1 FROM RIN1 b WHERE b."DocEntry" = dev."DocEntry" AND b."BaseType" = 13 AND b."BaseEntry" = e."DocEntry")
            AND l."ShortName" = e."CardCode" AND l."Account" = e."CtlAccount" AND l."BPLId" = e."Filial") AS "SaldoVfdv"
FROM entregas e
INNER JOIN vfet v ON v."DocEntry" = e."DocEntry"
WHERE
    (SELECT IFNULL(SUM(l."BalDueCred"), 0) FROM JDT1 l
        WHERE l."TransId" = v."TransId" AND l."ShortName" = e."CardCode" AND l."Account" = e."CtlAccount") > 0
ORDER BY e."Contrato", e."DocNum"
