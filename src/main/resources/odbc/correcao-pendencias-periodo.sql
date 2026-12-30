-- Data do SAP e situacao do periodo contabil de hoje: toda correcao e lancada com a data de hoje.
SELECT TO_NVARCHAR(CURRENT_DATE, 'YYYY-MM-DD') AS "Hoje", MAX(f."PeriodStat") AS "Situacao", COUNT(*) AS "Periodos"
FROM OFPR f
WHERE f."F_RefDate" <= CURRENT_DATE AND f."T_RefDate" >= CURRENT_DATE
