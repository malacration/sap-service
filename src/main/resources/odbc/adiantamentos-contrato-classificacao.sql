-- Adiantamentos (ODPI) do contrato com pago, apropriado e devolvido: base do AdiantamentoContratoService.
-- Apropriado = ODPI.DpmAppl, o saldo sacado que o proprio SAP mantem: INV9 das notas ativas menos RIN9 das devolucoes
-- ativas que devolveram o saque (conferido em todos os adiantamentos de producao e HMG em 2026-12-22).
-- CreditoDevolucao = adiantamento que a rotina cria com o valor de uma entrega apropriada devolvida no SAP; aponta para a
-- devolucao (ORIN), sem tipo de documento. Os outros que tem referencia apontam para o pedido (tipo 17).
-- Pelo sap-odbc: como view (SQLQueries) o Service Layer recusa o CASE e as subconsultas (Invalid SQL syntax).
SELECT D."DocEntry", D."DocNum", D."DocDate", D."DocDueDate", D."DocTotal", D."CANCELED" AS "Cancelado",
       D."DocStatus", COALESCE(P."Pago", 0) AS "Pago", COALESCE(P."PagamentosInvalidos", 0) AS "PagamentosInvalidos", COALESCE(D."DpmAppl", 0) AS "Apropriado", CASE WHEN D."DpmAppl" IS NULL THEN 1 ELSE 0 END AS "ApropriacoesInvalidas",
       CASE WHEN R."BaseEntry" IS NULL THEN 0 ELSE 1 END AS "Devolvido",
       CASE WHEN C."DocEntry" IS NULL THEN 0 ELSE 1 END AS "CreditoDevolucao"
FROM "ODPI" D
LEFT JOIN (
    SELECT L."DocEntry", SUM(L."SumApplied") AS "Pago",
           SUM(CASE WHEN L."SumApplied" IS NULL THEN 1 ELSE 0 END) AS "PagamentosInvalidos"
    FROM "RCT2" L INNER JOIN "ORCT" P ON P."DocEntry" = L."DocNum" AND P."Canceled" = 'N'
    WHERE L."InvType" = '203' GROUP BY L."DocEntry"
) P ON P."DocEntry" = D."DocEntry"
LEFT JOIN (
    SELECT DISTINCT L."BaseEntry" FROM "RIN1" L
    INNER JOIN "ORIN" N ON N."DocEntry" = L."DocEntry" AND N."CANCELED" = 'N'
    WHERE L."BaseType" = 203
) R ON R."BaseEntry" = D."DocEntry"
LEFT JOIN "ORIN" C ON C."DocEntry" = D."U_TX_DocEntryRef" AND COALESCE(D."U_TX_DocTypeRef", 14) = 14
    AND C."U_venda_futura" = D."U_venda_futura"
WHERE D."U_venda_futura" = :idContrato
ORDER BY D."DocDueDate" DESC, D."DocEntry" DESC
