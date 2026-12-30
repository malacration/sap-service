SELECT B."DocEntry", B."OurNumber" AS "NossoNumero", S."Description" AS "Status"
FROM "IV_IB_BillOfExchange" B
LEFT JOIN "IV_IB_BoeStatus" S ON S."ID" = B."Status"
WHERE B."DocType" = 203 AND B."DocEntry" IN (:docEntries)
