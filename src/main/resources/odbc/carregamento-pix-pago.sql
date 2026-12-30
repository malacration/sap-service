-- PIX pago de cada pedido da ordem de carregamento, numa consulta so para todos os pedidos.
--
-- O PIX gerado pelo pedido vira um adiantamento (ODPI) com U_TX_DocTypeRef = 17 e U_TX_DocEntryRef = pedido.
-- A SBO_SP_VALIDACAO_FINANCEIRA (sap-sql) exige o menor valor entre a soma dos saldos e o total da nota.
-- O carregamento consome os saldos por DocNum crescente, ate esse limite. A conta aqui e a mesma da trava:
--   pago (DocStatus 'C'), nao cancelado, sem devolucao (ORIN com base no adiantamento) e com saldo.
--   Saldo = total do adiantamento - ODPI.DpmAppl, o abatido que o proprio SAP mantem: notas nao canceladas (INV9) menos o que
--   devolucoes nao canceladas devolveram (RIN9). Contar so a INV9 prendia o saldo devolvido (ODPI 11928).
-- Pelo sap-odbc porque o SQLQueries do Service Layer nao aceita SUM/subconsulta no SELECT.
SELECT A."Pedido", A."DocEntry", A."DocNum", A."Saldo"
FROM (
    SELECT
        dpi."U_TX_DocEntryRef" AS "Pedido",
        dpi."DocEntry",
        dpi."DocNum",
        dpi."DocTotal" - IFNULL(dpi."DpmAppl", 0) AS "Saldo"
    FROM ODPI dpi
    WHERE dpi."U_TX_DocTypeRef" = 17
        AND dpi."U_TX_DocEntryRef" IN (:pedidos)
        AND dpi."CANCELED" = 'N'
        AND dpi."DocStatus" = 'C'
        AND NOT EXISTS (
            SELECT 1
            FROM RIN1 dv
            INNER JOIN ORIN dev ON dev."DocEntry" = dv."DocEntry"
            WHERE dv."BaseType" = 203
                AND dv."BaseEntry" = dpi."DocEntry"
                AND dev."CANCELED" = 'N'
        )
) A
WHERE A."Saldo" > 0.01
ORDER BY A."Pedido", A."DocNum"
