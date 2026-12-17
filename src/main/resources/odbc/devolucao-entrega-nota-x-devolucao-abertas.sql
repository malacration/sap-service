-- Partidas em aberto da nota de entrega e de UMA devolucao (ORIN) baseada nela, na conta controle da
-- nota, para a conciliacao nota x devolucao quando o SAP nao a fez sozinho
-- (DevolucaoEntregaVendaFuturaService.garantirNotaDevolucaoConciliadas):
--   NF   = debito em aberto da nota (ja descontadas as devolucoes anteriores conciliadas);
--   ORIN = credito em aberto da devolucao.
-- Saldos atuais (BalDueDeb/BalDueCred): devolucao parcial e segunda devolucao nao fecham pelo total.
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
    'ORIN' AS "Origem",
    devolucao."DocEntry" AS "Documento",
    linha."TransId" AS "TransId",
    linha."Line_ID" AS "Linha",
    linha."ShortName" AS "ShortName",
    linha."BalDueDeb" AS "Debito",
    linha."BalDueCred" AS "Credito"
FROM OINV nota
INNER JOIN ORIN devolucao ON devolucao."DocEntry" = :devolucao AND devolucao."CardCode" = nota."CardCode"
INNER JOIN JDT1 linha ON linha."TransId" = devolucao."TransId"
WHERE
    nota."DocEntry" = :nota
    AND linha."ShortName" = nota."CardCode"
    AND linha."Account" = nota."CtlAccount"
    AND (linha."BalDueDeb" <> 0 OR linha."BalDueCred" <> 0)
