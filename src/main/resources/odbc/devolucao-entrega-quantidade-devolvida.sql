-- Quantidade ja devolvida por linha da nota de entrega: soma das linhas de devolucao (ORIN nao
-- cancelada) copiadas da nota (BaseType 13, BaseEntry = nota, BaseLine = linha).
SELECT
    base."BaseLine" AS "Linha",
    SUM(base."Quantity") AS "Devolvido"
FROM RIN1 base
INNER JOIN ORIN devolucao ON devolucao."DocEntry" = base."DocEntry"
WHERE
    base."BaseType" = 13
    AND base."BaseEntry" = :nota
    AND devolucao."CANCELED" = 'N'
GROUP BY base."BaseLine"
