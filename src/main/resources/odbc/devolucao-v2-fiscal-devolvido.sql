-- Quantidade ja devolvida por linha da nota, para o arredondamento do frete fechar com o da nota.
-- Sem linhas = a nota nao tem devolucao (ConciliacaoVendaFuturaSchedule).
SELECT L."BaseLine", SUM(L."Quantity") AS "Devolvido"
FROM RIN1 L
JOIN ORIN R ON R."DocEntry" = L."DocEntry"
WHERE L."BaseType" = 13 AND L."BaseEntry" = :nota AND R."CANCELED" = 'N'
GROUP BY L."BaseLine"
