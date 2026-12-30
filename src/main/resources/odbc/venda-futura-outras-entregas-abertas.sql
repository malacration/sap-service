-- Outras entregas do contrato que ainda podem usar o saldo do adiantamento (sobra de centavos).
--
-- Usada antes de absorver a sobra na apropriacao (SobraAdiantamentoVendaFuturaService): so se absorve
-- quando nada mais do contrato pode consumir o adiantamento. Conta:
--   1) nota de entrega nao cancelada, com saldo nao devolvido e sem apropriacao ativa (fora a propria :nota);
--   2) pedido de retirada aberto (vai virar nota de entrega).
-- :nota = 0 conta todas (listagem de sobras da aba Pendentes de Baixa).
SELECT
    'NF' AS "Tipo",
    entrega."DocEntry" AS "DocEntry",
    entrega."DocNum" AS "DocNum"
FROM OINV entrega
WHERE
    entrega."U_venda_futura" = :contrato
    AND IFNULL(entrega."U_entrega_vf", '0') = '1'
    AND entrega."CANCELED" = 'N'
    AND entrega."DocEntry" <> :nota
    AND IFNULL(entrega."DocTotal", 0) > IFNULL((
        SELECT SUM(devolucao."DocTotal")
        FROM ORIN devolucao
        WHERE devolucao."CANCELED" = 'N'
            AND EXISTS (
                SELECT 1 FROM RIN1 linha
                WHERE linha."DocEntry" = devolucao."DocEntry"
                    AND linha."BaseType" = 13
                    AND linha."BaseEntry" = entrega."DocEntry"
            )
    ), 0)
    AND NOT EXISTS (
        SELECT 1
        FROM OINV apropriacao
        INNER JOIN INV9 sacado ON sacado."DocEntry" = apropriacao."DocEntry"
        WHERE apropriacao."U_TX_DocEntryRef" = entrega."DocEntry"
            AND apropriacao."CANCELED" = 'N'
    )
UNION ALL
SELECT
    'PEDIDO' AS "Tipo",
    pedido."DocEntry" AS "DocEntry",
    pedido."DocNum" AS "DocNum"
FROM ORDR pedido
WHERE
    pedido."U_venda_futura" = :contrato
    AND pedido."CANCELED" = 'N'
    AND pedido."DocStatus" = 'O'
