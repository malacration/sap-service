-- Pedidos nao cancelados do cliente e do contrato (0 = sem contrato) criados depois de :antes, com a quantidade de cada item.
-- Fica fora o documento que ja e de outra autorizacao: duas vendas iguais nao dividem o mesmo.
SELECT c."DocEntry", c."DocNum", l."ItemCode" AS "Item", SUM(l."Quantity") AS "Quantidade"
FROM "ORDR" c
INNER JOIN "RDR1" l ON l."DocEntry" = c."DocEntry"
WHERE c."CardCode" = :cliente AND IFNULL(c."U_venda_futura", 0) = :contrato AND c."DocEntry" > :antes AND c."CANCELED" = 'N'
  AND NOT EXISTS (SELECT 1 FROM "@AUTORIZACAO" a WHERE a."U_docEntryCriado" = c."DocEntry" AND a."U_tipoDocumento" = 'PEDIDO_VENDA')
GROUP BY c."DocEntry", c."DocNum", l."ItemCode"
ORDER BY c."DocEntry"
