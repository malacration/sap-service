-- Frete lancado na propria linha da nota (INV2). O SAP nao copia para a devolucao.
SELECT E."LineNum", E."GroupNum", E."ExpnsCode", E."LineTotal"
FROM INV2 E
WHERE E."DocEntry" = :nota AND E."LineTotal" <> 0
