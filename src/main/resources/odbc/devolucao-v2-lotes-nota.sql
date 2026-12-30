SELECT B."BaseLinNum", B."ItemCode", B."WhsCode", B."BatchNum", B."Quantity", B."Direction"
FROM IBT1 B
WHERE B."BaseType" = 13 AND B."BaseEntry" = :nota
