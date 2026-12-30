SELECT
    dp."TransId",
    dp."CardCode" AS "ShortName",
    IFNULL(dp."U_vencimento_original", p."DueDate") AS "DueDate"
FROM
    ODPI dp
    INNER JOIN DPI6 p ON p."DocEntry" = dp."DocEntry"
WHERE
    dp."U_venda_futura" = :idContrato
    AND dp."CANCELED" = 'N'
    AND dp."CardCode" = :cardCode
    AND p."Status" = 'O'
    AND p."InsTotal" <> 0
    AND (
        (dp."U_vencimento_original" IS NOT NULL AND dp."U_vencimento_original" <= :dataLimite)
        OR (dp."U_vencimento_original" IS NULL AND p."DueDate" <= :dataLimite)
    )
