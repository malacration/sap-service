-- Notas ativas de um pedido, feitas direto dele ou por uma entrega. "Encerrado" = não há mais nada a faturar no pedido.
SELECT N."DocNum" AS "Nota", MAX(CASE WHEN P."DocStatus" = 'C' THEN 1 ELSE 0 END) AS "Encerrado",
       MAX(N."DocTotal" - IFNULL(N."PaidToDate", 0)) AS "EmAberto"
FROM "ORDR" P
INNER JOIN (
    SELECT L."DocEntry" AS "Nota", L."BaseEntry" AS "Pedido"
    FROM "INV1" L
    WHERE L."BaseType" = 17 AND L."BaseEntry" = :pedido
    UNION
    SELECT L."DocEntry" AS "Nota", E."BaseEntry" AS "Pedido"
    FROM "DLN1" E
    INNER JOIN "INV1" L ON L."BaseType" = 15 AND L."BaseEntry" = E."DocEntry" AND L."BaseLine" = E."LineNum"
    WHERE E."BaseType" = 17 AND E."BaseEntry" = :pedido
) O ON O."Pedido" = P."DocEntry"
INNER JOIN "OINV" N ON N."DocEntry" = O."Nota"
WHERE N."CANCELED" = 'N'
GROUP BY N."DocNum"
ORDER BY 1
