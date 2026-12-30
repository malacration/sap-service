-- Frete já cobrado de cada pedido: despesas das notas ativas dele (direto ou por entrega) menos as das devoluções ativas dessas notas.
-- TotalExpns, e não a despesa 1: a nota de simples faturamento lança o frete na despesa 5. Devolução sem ligação com a nota não aparece aqui.
-- "Misturados": notas ou devoluções com frete que juntam este e outro pedido; não dá para saber quanto é de cada um.
-- :pedidos  DocEntry dos pedidos. Volta uma linha por pedido, também sem nota.
WITH ORIGEM AS (
    SELECT L."DocEntry" AS "Nota", L."BaseEntry" AS "Pedido"
    FROM "INV1" L
    WHERE L."BaseType" = 17
    UNION
    SELECT L."DocEntry" AS "Nota", E."BaseEntry" AS "Pedido"
    FROM "DLN1" E
    INNER JOIN "INV1" L ON L."BaseType" = 15 AND L."BaseEntry" = E."DocEntry" AND L."BaseLine" = E."LineNum"
    WHERE E."BaseType" = 17
), NOTAS AS (
    SELECT O."Pedido", N."DocEntry" AS "Nota", IFNULL(N."TotalExpns", 0) AS "Frete"
    FROM ORIGEM O
    INNER JOIN "OINV" N ON N."DocEntry" = O."Nota"
    WHERE O."Pedido" IN (:pedidos) AND N."CANCELED" = 'N'
), DEVOLUCOES AS (
    SELECT DISTINCT N."Pedido", R."DocEntry" AS "Devolucao", IFNULL(R."TotalExpns", 0) AS "Frete"
    FROM NOTAS N
    INNER JOIN "RIN1" L ON L."BaseType" = 13 AND L."BaseEntry" = N."Nota"
    INNER JOIN "ORIN" R ON R."DocEntry" = L."DocEntry"
    WHERE R."CANCELED" = 'N'
)
SELECT P."DocEntry" AS "Pedido",
       IFNULL((SELECT SUM(N."Frete") FROM NOTAS N WHERE N."Pedido" = P."DocEntry"), 0)
         - IFNULL((SELECT SUM(D."Frete") FROM DEVOLUCOES D WHERE D."Pedido" = P."DocEntry"), 0) AS "Cobrado",
       (SELECT COUNT(DISTINCT N."Nota") FROM NOTAS N INNER JOIN ORIGEM O ON O."Nota" = N."Nota" AND O."Pedido" <> N."Pedido"
         WHERE N."Pedido" = P."DocEntry" AND N."Frete" <> 0)
         + (SELECT COUNT(DISTINCT D."Devolucao") FROM DEVOLUCOES D
             INNER JOIN "RIN1" L ON L."DocEntry" = D."Devolucao" AND L."BaseType" = 13
             INNER JOIN ORIGEM O ON O."Nota" = L."BaseEntry" AND O."Pedido" <> D."Pedido"
             WHERE D."Pedido" = P."DocEntry" AND D."Frete" <> 0) AS "Misturados"
FROM "ORDR" P
WHERE P."DocEntry" IN (:pedidos)
