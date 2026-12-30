SELECT
	adiantamento."DpmAppl" AS soma
FROM
	ODPI adiantamento
WHERE
	adiantamento."DocEntry" = :docEntry
