-- ICMS desonerado do frete de cada pedido, por linha de produto: o SAP distribui o frete nas linhas e calcula o imposto de cada parte.
-- Só as despesas sem frete negociado: nas outras o desonerado é a diferença entre o lançado e o negociado.
-- RDR4 com RelateType 13 = imposto do frete; GroupNum = linha da despesa (RDR3) e LineNum = linha do produto (RDR1).
-- :pedidos  DocEntry dos pedidos. Pedido sem desonerado no frete não volta.
SELECT T."DocEntry" AS "Pedido", T."LineNum" AS "Linha", SUM(T."TaxSum") AS "Desonerado"
FROM "RDR4" T
INNER JOIN "RDR3" D ON D."DocEntry" = T."DocEntry" AND D."LineNum" = T."GroupNum"
WHERE T."DocEntry" IN (:pedidos)
  AND T."RelateType" = 13
  AND T."Unencumbrd" = 'Y'
  AND T."TaxSum" <> 0
  AND IFNULL(D."U_frete_negociado", 0) <= 0
GROUP BY T."DocEntry", T."LineNum"
