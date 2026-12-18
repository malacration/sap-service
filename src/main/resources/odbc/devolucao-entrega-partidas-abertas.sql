-- Partidas em aberto do cliente, na conta controle da nota de entrega, que fecham a devolucao de uma
-- entrega de venda futura nao apropriada (DevolucaoEntregaVendaFuturaService / ConciliacaoDevolucaoEntrega):
--   NF   = debito da propria nota (o que sobrou depois da conciliacao com as devolucoes);
--   VFDV = debito do estorno da reclassificacao de cada devolucao (ORIN nao cancelada baseada na nota);
--   VFET = credito da reclassificacao da entrega (:vfet).
-- Saldos atuais (BalDueDeb/BalDueCred), nao o total do documento: a segunda devolucao parcial reabre
-- a nota e o VFDV anterior ao cancelar a conciliacao.
-- O VFDV e achado pela referencia (DocNum da devolucao), memo com o numero da devolucao e filial da
-- nota; lancamento estornado fica de fora.
SELECT
    'NF' AS "Origem",
    nota."DocEntry" AS "Documento",
    linha."TransId" AS "TransId",
    linha."Line_ID" AS "Linha",
    linha."ShortName" AS "ShortName",
    linha."BalDueDeb" AS "Debito",
    linha."BalDueCred" AS "Credito"
FROM OINV nota
INNER JOIN JDT1 linha ON linha."TransId" = nota."TransId"
WHERE
    nota."DocEntry" = :nota
    AND linha."ShortName" = nota."CardCode"
    AND linha."Account" = nota."CtlAccount"
    AND (linha."BalDueDeb" <> 0 OR linha."BalDueCred" <> 0)
UNION ALL
SELECT
    'VFET' AS "Origem",
    nota."DocEntry" AS "Documento",
    linha."TransId" AS "TransId",
    linha."Line_ID" AS "Linha",
    linha."ShortName" AS "ShortName",
    linha."BalDueDeb" AS "Debito",
    linha."BalDueCred" AS "Credito"
FROM OINV nota
INNER JOIN JDT1 linha ON linha."TransId" = :vfet
WHERE
    nota."DocEntry" = :nota
    AND linha."ShortName" = nota."CardCode"
    AND linha."Account" = nota."CtlAccount"
    AND (linha."BalDueDeb" <> 0 OR linha."BalDueCred" <> 0)
UNION ALL
SELECT
    'VFDV' AS "Origem",
    devolucao."DocEntry" AS "Documento",
    linha."TransId" AS "TransId",
    linha."Line_ID" AS "Linha",
    linha."ShortName" AS "ShortName",
    linha."BalDueDeb" AS "Debito",
    linha."BalDueCred" AS "Credito"
FROM OINV nota
INNER JOIN ORIN devolucao ON devolucao."CardCode" = nota."CardCode"
    AND devolucao."CANCELED" = 'N'
    AND EXISTS (
        SELECT 1 FROM RIN1 base
        WHERE base."DocEntry" = devolucao."DocEntry"
            AND base."BaseType" = 13
            AND base."BaseEntry" = nota."DocEntry"
    )
INNER JOIN OJDT estorno ON estorno."Ref1" = TO_NVARCHAR(devolucao."DocNum")
    AND estorno."TransCode" = 'VFDV'
    AND estorno."Memo" LIKE '%NF Num ' || TO_NVARCHAR(devolucao."DocNum")
    AND estorno."StornoToTr" IS NULL
    AND NOT EXISTS (SELECT 1 FROM OJDT reverso WHERE reverso."StornoToTr" = estorno."TransId")
INNER JOIN JDT1 linha ON linha."TransId" = estorno."TransId"
WHERE
    nota."DocEntry" = :nota
    AND linha."ShortName" = nota."CardCode"
    AND linha."Account" = nota."CtlAccount"
    AND linha."BPLId" = nota."BPLId"
    AND (linha."BalDueDeb" <> 0 OR linha."BalDueCred" <> 0)
