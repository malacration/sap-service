SELECT I."LineNum", I."ItemCode", I."Dscription", I."unitMsr", I."Quantity", I."InvQty",
       I."LineTotal", I."PriceBefDi", I."DiscPrcnt", I."BaseType", I."WhsCode", T."ManBtchNum", T."ManSerNum", W."BinActivat"
FROM INV1 I
JOIN OITM T ON T."ItemCode" = I."ItemCode"
JOIN OWHS W ON W."WhsCode" = I."WhsCode"
WHERE I."DocEntry" = :nota
