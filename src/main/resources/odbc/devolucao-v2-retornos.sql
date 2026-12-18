SELECT R."DocEntry", R."LineNum", R."BaseLine", R."ItemCode", R."WhsCode", R."Quantity", R."InvQty",
       B."BatchNum", B."Quantity" AS "BatchQty", B."Direction", B."ItemCode" AS "BatchItem", B."WhsCode" AS "BatchWhs"
FROM RIN1 R
JOIN ORIN O ON O."DocEntry" = R."DocEntry" AND O."CANCELED" = 'N'
LEFT JOIN IBT1 B ON B."BaseType" = 14 AND B."BaseEntry" = R."DocEntry" AND B."BaseLinNum" = R."LineNum"
WHERE R."BaseType" = 13 AND R."BaseEntry" = :nota
