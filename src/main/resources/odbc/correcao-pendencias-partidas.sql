-- Linhas do cliente e das contas de adiantamento (:contas) dos lancamentos :ids, com o saldo em aberto e as
-- conciliacoes ativas de que cada linha participa (uma linha por conciliacao). "Membros" lista todas as linhas da
-- conciliacao: cancelar uma conciliacao desfaz todas, entao um membro a mais tambem recusa a correcao.
SELECT
    l."TransId" AS "TransId",
    l."Line_ID" AS "Linha",
    l."Account" AS "Conta",
    CASE WHEN l."ShortName" = l."Account" THEN 'N' ELSE 'S' END AS "Parceiro",
    l."Debit" AS "Debito",
    l."Credit" AS "Credito",
    l."BalDueDeb" AS "AbertoDebito",
    l."BalDueCred" AS "AbertoCredito",
    c."ReconNum" AS "Conciliacao",
    c."ReconType" AS "TipoConciliacao",
    c."Membros" AS "Membros"
FROM JDT1 l
LEFT JOIN (
    SELECT i."TransId", i."TransRowId", o."ReconNum", o."ReconType",
        (SELECT STRING_AGG(TO_NVARCHAR(k."TransId") || '/' || TO_NVARCHAR(k."TransRowId"), ',' ORDER BY k."TransId", k."TransRowId")
         FROM ITR1 k WHERE k."ReconNum" = o."ReconNum") AS "Membros"
    FROM ITR1 i
    INNER JOIN OITR o ON o."ReconNum" = i."ReconNum" AND o."Canceled" = 'N'
    WHERE i."TransId" IN (:ids)
) c ON c."TransId" = l."TransId" AND c."TransRowId" = l."Line_ID"
WHERE l."TransId" IN (:ids)
    AND (l."ShortName" <> l."Account" OR l."Account" IN (:contas))
