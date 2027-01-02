-- Contratos abertos/entregues sem adiantamento em aberto, com o total apropriado (0 em :contrato = todos).
-- Saques de creditos de devolucao nao entram no total apropriado: esse valor ja veio do adiantamento original.
--   perda = perda de centavos lancada nas baixas com spread das entregas ativas do contrato (AROU "Ajuste de spread...");
--   a estornada pelo SAP ou pela devolucao do portal ("Estorno lanc <TransId> NF ...") nao conta.
-- Adiantamento com valor que nenhuma nota usou, nem que seja um centavo, segura o contrato: e credito do cliente, a devolver ou a usar
-- em outro contrato (decisao do usuario de 2026-12-28).
-- DocNum se repete entre series e filiais: o contrato no memo, o cliente e a filial identificam o lancamento.
WITH
perda AS (
    SELECT entrega."U_venda_futura" AS "Contrato", SUM(l."Credit" - l."Debit") AS "Valor"
    FROM OINV entrega
    INNER JOIN OJDT j ON j."Ref1" = TO_NVARCHAR(entrega."DocNum") AND j."TransCode" = 'AROU'
        AND j."Memo" LIKE 'Ajuste de spread na baixa manual%| Cont ' || entrega."U_venda_futura" || ' |%'
    INNER JOIN JDT1 l ON l."TransId" = j."TransId" AND l."ShortName" = entrega."CardCode" AND l."BPLId" = entrega."BPLId"
    WHERE (:contrato = 0 OR entrega."U_venda_futura" = :contrato)
        AND entrega."U_entrega_vf" = '1'
        AND entrega."CANCELED" = 'N'
        AND j."StornoToTr" IS NULL
        AND NOT EXISTS (SELECT 1 FROM OJDT r WHERE r."StornoToTr" = j."TransId")
        AND NOT EXISTS (
            SELECT 1 FROM OJDT e
            WHERE e."TransCode" = 'AROU' AND e."Ref1" = j."Ref1"
                AND e."Memo" LIKE 'Estorno lanc ' || j."TransId" || ' NF %'
                AND e."StornoToTr" IS NULL
                AND NOT EXISTS (SELECT 1 FROM OJDT x WHERE x."StornoToTr" = e."TransId")
        )
    GROUP BY entrega."U_venda_futura"
)
SELECT
	vf."DocEntry" AS "docEntry",
	sum(adt."DrawnSum") AS "apropriado",
	COALESCE(MAX(perda."Valor"), 0) AS "perda"
FROM
	"@AR_CONTRATO_FUTURO" vf
	LEFT JOIN ODPI boleto ON vf."DocEntry" = boleto."U_venda_futura" AND boleto."DocStatus" <> 'C' AND boleto."CANCELED" = 'N'
	INNER JOIN OINV nota ON nota."U_venda_futura" = vf."DocEntry"
	INNER JOIN INV9 adt ON nota."DocEntry" = adt."DocEntry"
	LEFT JOIN perda ON perda."Contrato" = vf."DocEntry"
WHERE
    (:contrato = 0 OR vf."DocEntry" = :contrato)
    AND vf."U_status" IN ('aberto', 'entregue')
	AND nota."CANCELED" = 'N'
	AND NOT EXISTS (
		SELECT 1 FROM ODPI adiantamento
		INNER JOIN ORIN origem ON origem."DocEntry" = adiantamento."U_TX_DocEntryRef"
			AND COALESCE(adiantamento."U_TX_DocTypeRef", 14) = 14
			AND origem."U_venda_futura" = adiantamento."U_venda_futura"
		WHERE adiantamento."DocEntry" = adt."BaseAbs"
	)
	AND NOT EXISTS (
		SELECT 1 FROM RIN1 dev
		INNER JOIN ORIN devolucao ON devolucao."DocEntry" = dev."DocEntry" AND devolucao."CANCELED" = 'N'
		WHERE dev."BaseEntry" = nota."DocEntry" AND dev."BaseType" = nota."ObjType"
	)
	AND boleto."DocEntry" IS NULL
	AND NOT EXISTS (
		SELECT 1 FROM ODPI credito
		WHERE credito."U_venda_futura" = vf."DocEntry" AND credito."CANCELED" = 'N'
			AND credito."DocTotal" > IFNULL(credito."DpmAppl", 0)
			AND NOT EXISTS (
				SELECT 1 FROM RIN1 linha
				INNER JOIN ORIN devolvido ON devolvido."DocEntry" = linha."DocEntry" AND devolvido."CANCELED" = 'N'
				WHERE linha."BaseType" = 203 AND linha."BaseEntry" = credito."DocEntry"
			)
	)
	AND EXISTS(SELECT 1 FROM "ODPI" WHERE "ODPI"."U_venda_futura" = vf."DocEntry" AND "ODPI"."CANCELED" = 'N')
GROUP BY
	vf."DocEntry"
