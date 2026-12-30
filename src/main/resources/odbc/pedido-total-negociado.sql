-- Pedido com desconto no cabecalho: o total ja e o negociado? Usada por CalculoDesoneradoPedido, que troca as tabelas
-- (ORDR, RDR1, RDR3) pelas da cotacao ou do rascunho.
--
-- Mesma conta e mesma folga do erro 88 (SBO_SP_VALIDACAO_VENDA, bloco do pedido, no sap-sql): mudou la, muda aqui.
--   Esperado = linhas (negociado x quantidade, ou LineTotal sem negociado) + despesas, com o frete negociado.
--   Tolerancia = funcao "Tolerancia_Arredondamento_Desonerado" escrita por extenso: o usuario do sap-odbc nao
--   tem permissao para chamar a funcao.
-- Linha de utilizacao sem cobranca (FreeChrgBP) fica fora da soma, como la. Pedido so com essas linhas nao devolve nada.
-- Diferencas em relacao ao erro 88, que aqui recusariam a resposta em vez de dispensar a conferencia: cliente que e
-- filial nossa e pedido sem nenhum preco negociado tambem voltam. Quem decide o que fazer com eles e o Kotlin.
SELECT
    ROUND(
        SUM(
            CASE
                WHEN COALESCE(linha."U_preco_negociado", 0) > 0
                    THEN ROUND(linha."U_preco_negociado" * linha."Quantity", 2)
                ELSE ROUND(COALESCE(linha."LineTotal", 0), 2)
            END
        )
        + MAX(
            COALESCE(cab."TotalExpns", 0)
            - COALESCE(frete."FreteLancado", 0)
            + COALESCE(frete."FreteEsperado", 0)
        ),
        2
    ) AS "Esperado",
    ROUND(MAX(cab."DocTotal"), 2) AS "Total",
    0.05 + 0.0001 * SUM(COALESCE(linha."Quantity", 0)) + 0.02 * COUNT(1) AS "Tolerancia",
    (
        SELECT COUNT(1) FROM "RDR1" negociada
        WHERE negociada."DocEntry" = :pedido
          AND COALESCE(negociada."U_preco_negociado", 0) > 0
    ) AS "LinhasNegociadas"
FROM "ORDR" cab
INNER JOIN "RDR1" linha ON linha."DocEntry" = cab."DocEntry"
INNER JOIN "OUSG" usg ON usg."ID" = linha."Usage"
LEFT JOIN (
    SELECT d."DocEntry",
        SUM(COALESCE(d."LineTotal", 0)) AS "FreteLancado",
        SUM(
            CASE
                WHEN COALESCE(d."U_frete_negociado", 0) > 0 THEN d."U_frete_negociado"
                ELSE COALESCE(d."LineTotal", 0)
            END
        ) AS "FreteEsperado"
    FROM "RDR3" d
    WHERE d."ExpnsCode" = 1
      AND d."DocEntry" = :pedido
    GROUP BY d."DocEntry"
) frete ON frete."DocEntry" = cab."DocEntry"
WHERE cab."DocEntry" = :pedido
  AND COALESCE(usg."FreeChrgBP", 'N') = 'N'
GROUP BY cab."DocEntry"
