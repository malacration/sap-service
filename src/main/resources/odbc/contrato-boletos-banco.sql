-- Boletos bancarios (BankPlus) dos adiantamentos de um contrato de venda futura: aba "Boletos" do contrato.
--
-- O adiantamento (ODPI) e o titulo no SAP; o boleto e o registro no banco (IV_IB_BillOfExchange, DocType 203).
-- Adiantamento devolvido na troca perde o U_venda_futura, por isso o contrato tambem e achado pelo
-- "Comments" que o BankPlus grava ao gerar o boleto ("Fatura de adiantamento venda futura. Contrato N").
--
-- Todas as linhas, inclusive boleto cancelado e reemitido: a aba e o historico do banco.
-- "AdiantamentoDesfeito" = ODPI cancelado ou com devolucao (ORIN ativa com base 203) no SAP.
SELECT
    B."ID"                AS "Id",
    B."DocEntry"          AS "Adiantamento",
    A."DocNum"            AS "AdiantamentoNum",
    B."InstallmentID"     AS "Parcela",
    B."OurNumber"         AS "NossoNumero",
    B."DueDate"           AS "Vencimento",
    B."ValueDocument"     AS "Valor",
    BS."Description"      AS "Status",
    BSI."Description"     AS "Situacao",
    B."DataOcorrencia"    AS "Ocorrencia",
    CASE WHEN A."CANCELED" <> 'N' OR EXISTS (
        SELECT 1 FROM RIN1 L JOIN ORIN D ON D."DocEntry" = L."DocEntry" AND D."CANCELED" = 'N'
        WHERE L."BaseType" = 203 AND L."BaseEntry" = A."DocEntry"
    ) THEN 'S' ELSE 'N' END AS "AdiantamentoDesfeito"
FROM "IV_IB_BillOfExchange" B
JOIN ODPI A ON A."DocEntry" = B."DocEntry"
LEFT JOIN "IV_IB_BoeStatus" BS ON BS."ID" = B."Status"
LEFT JOIN "IV_IB_BillOfExchangeSituation" BSI ON BSI."ID" = B."Situation"
WHERE B."DocType" = 203
  AND (A."U_venda_futura" = :contrato OR B."Comments" = 'Fatura de adiantamento venda futura. Contrato ' || :contrato)
ORDER BY B."DueDate", B."ID"
