SELECT D."DocEntry", D."DocNum", D."DocDueDate", D."DocTotal", D."CANCELED" AS "Cancelado",
       D."DocStatus", COALESCE(P."Pago", 0) AS "Pago", COALESCE(A."Apropriado", 0) AS "Apropriado",
       CASE WHEN R."BaseEntry" IS NULL THEN 0 ELSE 1 END AS "Devolvido"
FROM "ODPI" D
LEFT JOIN (
    SELECT L."DocEntry", SUM(L."SumApplied") AS "Pago"
    FROM "RCT2" L INNER JOIN "ORCT" P ON P."DocEntry" = L."DocNum" AND P."Canceled" = 'N'
    WHERE L."InvType" = '203' GROUP BY L."DocEntry"
) P ON P."DocEntry" = D."DocEntry"
LEFT JOIN (
    SELECT L."BaseAbs", SUM(L."DrawnSum") AS "Apropriado"
    FROM "INV9" L INNER JOIN "OINV" N ON N."DocEntry" = L."DocEntry" AND N."CANCELED" = 'N'
    GROUP BY L."BaseAbs"
) A ON A."BaseAbs" = D."DocEntry"
LEFT JOIN (
    SELECT DISTINCT L."BaseEntry" FROM "RIN1" L
    INNER JOIN "ORIN" N ON N."DocEntry" = L."DocEntry" AND N."CANCELED" = 'N'
    WHERE L."BaseType" = 203
) R ON R."BaseEntry" = D."DocEntry"
WHERE D."U_venda_futura" = :idContrato
ORDER BY D."DocDueDate" DESC, D."DocEntry" DESC
