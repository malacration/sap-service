-- Partidas em aberto na conta redutora (venda-futura.conta-controle, :conta) do cliente da nota de entrega,
-- no lado da reclassificacao que a devolucao pelo portal fecha (ConciliacaoRedutoraDevolucao):
--   VFET        = debito da linha da conta controle da reclassificacao da nota (:vfet);
--   VFDV        = credito do estorno da reclassificacao de cada devolucao (ORIN nao cancelada baseada na nota);
--   APROPRIACAO = credito de uma apropriacao ativa da nota (a reapropriacao do saldo; "Operacao" diz de
--                 qual devolucao do portal ela e, para a nova tentativa so conciliar);
--   SOBRA / SPREAD / ESTORNO = ganho da sobra, perda do spread e os estornos manuais deles (Ref1 = nota),
--                 que se anulam aos pares depois do cancelamento da conciliacao da apropriacao.
-- Saldos atuais (BalDueDeb/BalDueCred) e so linhas da filial e do cliente da nota. O VFDV e achado pela
-- mesma chave de devolucao-entrega-partidas-abertas.sql; lancamento estornado pelo SAP fica de fora.
WITH
nota AS (
    SELECT n."DocEntry", TO_NVARCHAR(n."DocNum") AS "DocNum", n."CardCode", n."BPLId"
    FROM OINV n WHERE n."DocEntry" = :nota
),
devolucao AS (
    SELECT d."DocEntry", TO_NVARCHAR(d."DocNum") AS "DocNum"
    FROM ORIN d
    WHERE d."CANCELED" = 'N'
        AND EXISTS (SELECT 1 FROM RIN1 b WHERE b."DocEntry" = d."DocEntry" AND b."BaseType" = 13 AND b."BaseEntry" = :nota)
),
lancamento AS (
    SELECT :vfet AS "TransId", 'VFET' AS "Origem", NULL AS "Documento", NULL AS "Operacao" FROM DUMMY
    UNION ALL
    SELECT e."TransId", 'VFDV', d."DocEntry", NULL
    FROM OJDT e
    INNER JOIN devolucao d ON e."Ref1" = d."DocNum"
    WHERE e."TransCode" = 'VFDV'
        AND e."Memo" LIKE '%NF Num ' || d."DocNum"
        AND e."StornoToTr" IS NULL
        AND NOT EXISTS (SELECT 1 FROM OJDT r WHERE r."StornoToTr" = e."TransId")
    UNION ALL
    SELECT a."TransId", 'APROPRIACAO', a."DocEntry", a."U_operacao_portal"
    FROM OINV a
    WHERE a."U_TX_DocEntryRef" = :nota
        AND a."CANCELED" = 'N'
        AND EXISTS (SELECT 1 FROM INV9 s WHERE s."DocEntry" = a."DocEntry")
    UNION ALL
    SELECT j."TransId",
        CASE WHEN j."Memo" LIKE 'Sobra adt NF %' THEN 'SOBRA'
             WHEN j."Memo" LIKE 'Ajuste de spread na baixa manual%' THEN 'SPREAD'
             ELSE 'ESTORNO' END,
        NULL, NULL
    FROM OJDT j
    WHERE j."TransCode" = 'AROU'
        AND j."Ref1" = (SELECT "DocNum" FROM nota)
        AND (j."Memo" LIKE 'Sobra adt NF %' OR j."Memo" LIKE 'Ajuste de spread na baixa manual%' OR j."Memo" LIKE 'Estorno lanc %')
        AND j."StornoToTr" IS NULL
        AND NOT EXISTS (SELECT 1 FROM OJDT r WHERE r."StornoToTr" = j."TransId")
)
SELECT
    x."Origem" AS "Origem",
    x."Documento" AS "Documento",
    x."Operacao" AS "Operacao",
    l."TransId" AS "TransId",
    l."Line_ID" AS "Linha",
    l."ShortName" AS "ShortName",
    l."BalDueDeb" AS "Debito",
    l."BalDueCred" AS "Credito"
FROM lancamento x
INNER JOIN JDT1 l ON l."TransId" = x."TransId"
WHERE
    l."Account" = :conta
    AND l."ShortName" = (SELECT "CardCode" FROM nota)
    AND l."BPLId" = (SELECT "BPLId" FROM nota)
    AND (l."BalDueDeb" <> 0 OR l."BalDueCred" <> 0)
