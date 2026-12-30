-- Valor das ORIN nao canceladas copiadas da nota de entrega.
-- "UltimaDevolucao" (nula sem devolucao) e a chave estavel da reapropriacao do saldo.
-- O saldo apropriavel e OINV.DocTotal menos este total (mesma regra do passo k do retorno portal).
SELECT IFNULL(SUM(devolucao."DocTotal"), 0) AS "Devolvido", MAX(devolucao."DocEntry") AS "UltimaDevolucao"
FROM ORIN devolucao
WHERE devolucao."CANCELED" = 'N'
    AND EXISTS (
        SELECT 1
        FROM RIN1 linha
        WHERE linha."DocEntry" = devolucao."DocEntry"
            AND linha."BaseType" = 13
            AND linha."BaseEntry" = :nota
    )
