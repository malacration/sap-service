SELECT
    "DocEntry" AS "docEntry",
    "CardCode" AS "cardCode",
    "DocTotal" AS "docTotal",
    "DocDueDate" AS "docDueDate",
    "BPLId" AS "bplId",
    "U_vencimento_original" AS "original"
FROM "ODPI"
WHERE "DocEntry" = :docEntry
