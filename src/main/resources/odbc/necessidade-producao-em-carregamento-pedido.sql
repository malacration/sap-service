-- Parte pedido da coluna Em carregamento de um produto: linhas de pedido de venda ligadas a uma ordem de
-- carregamento Aberta (U_Status = 'Aberto'). Mesma conta da CTE EM_CARREG_PEDIDO de necessidade-producao.sql,
-- na unidade de estoque, uma linha por pedido, deposito e ordem. OrdemCarregamento e o DocEntry da ordem.
-- Quantidade/Entregue/Saldo sao os da linha do pedido (ela esta em uma ordem so).
--
-- Binds:
--   :itemCode     produto
--   :filiais      filiais escolhidas: a filial do pedido e a da nota
--   :utilizacoes  utilizacoes de simples faturamento (pedido delas fica de fora; a nota delas entra)
-- Separado da parte da nota: bancos antigos tem a ordem de carregamento mas nao os campos de retirada da nota.
SELECT
    'PEDIDO'                                             AS "Tipo",
    pedido."DocEntry"                                    AS "DocEntry",
    pedido."DocNum"                                      AS "DocNum",
    TO_VARCHAR(pedido."DocDate", 'YYYY-MM-DD')           AS "Data",
    TO_VARCHAR(pedido."DocDueDate", 'YYYY-MM-DD')        AS "Previsao",
    pedido."CardCode"                                    AS "CardCode",
    pedido."CardName"                                    AS "CardName",
    IFNULL(pedido."BPLId", 0)                            AS "BPLId",
    pedido."BPLName"                                     AS "BPLName",
    linha."WhsCode"                                      AS "Deposito",
    vendedor."SlpName"                                   AS "Vendedor",
    pedido."U_venda_futura"                              AS "ContratoVendaFutura",
    ordem."DocEntry"                                     AS "OrdemCarregamento",
    SUM(linha."InvQty")                                  AS "Quantidade",
    SUM(linha."InvQty" - linha."OpenInvQty")             AS "Entregue",
    0                                                    AS "EmPedido",
    SUM(linha."OpenInvQty")                              AS "Saldo"
FROM ORDR pedido
INNER JOIN RDR1 linha ON linha."DocEntry" = pedido."DocEntry"
INNER JOIN "@ORD_CARREGAMENTO" ordem ON ordem."DocEntry" = linha."U_ORD_CARREGAMENTO"
LEFT JOIN OSLP vendedor ON vendedor."SlpCode" = pedido."SlpCode"
WHERE
    ordem."U_Status" = 'Aberto'
    AND pedido."CANCELED" = 'N'
    AND linha."LineStatus" = 'O'
    AND linha."ItemCode" = :itemCode
    AND pedido."BPLId" IN (:filiais)
    AND IFNULL(linha."Usage", -1) NOT IN (:utilizacoes)
GROUP BY
    pedido."DocEntry", pedido."DocNum", pedido."DocDate", pedido."DocDueDate", pedido."CardCode",
    pedido."CardName", pedido."BPLId", pedido."BPLName", vendedor."SlpName", pedido."U_venda_futura",
    linha."WhsCode", ordem."DocEntry"
ORDER BY pedido."DocDueDate", pedido."DocNum"
