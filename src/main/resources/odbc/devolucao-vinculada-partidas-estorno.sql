-- Partidas do cliente ainda em aberto na reclassificacao da entrega (:vfet) e no estorno dela (:vfdv), nas duas contas:
-- a conta controle e a redutora. Usada pelo "Vincular devolucao" (ConciliacaoEstornoReclassificacao).
-- Saldos atuais (BalDueDeb/BalDueCred): par ja conciliado nao volta, e a nova tentativa so fecha o que faltou.
SELECT
    linha."TransId" AS "TransId",
    linha."Line_ID" AS "Linha",
    linha."Account" AS "Conta",
    linha."ShortName" AS "ShortName",
    linha."BalDueDeb" AS "Debito",
    linha."BalDueCred" AS "Credito"
FROM OINV nota
INNER JOIN JDT1 linha ON linha."TransId" IN (:vfet, :vfdv)
WHERE
    nota."DocEntry" = :nota
    AND linha."ShortName" = nota."CardCode"
    AND (linha."BalDueDeb" <> 0 OR linha."BalDueCred" <> 0)
