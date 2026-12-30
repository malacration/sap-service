SELECT O."DocTotal", O."TotalExpns", O."DiscSum", A."SumDec", A."QtyDec",
       (SELECT SUM(L."LineTotal") FROM INV1 L WHERE L."DocEntry" = O."DocEntry") AS "TotalLinhas"
FROM OINV O
CROSS JOIN OADM A
WHERE O."DocEntry" = :nota
