-- Linhas de pedido (abertas ou ja fechadas pelo destino) que ja tem documento de destino (ex.: faturada e devolvida em parte; TargetType -1 = sem destino, TrgetEntry vem 0 ou nulo): o SAP recusa alterar o U_ORD_CARREGAMENTO delas.
-- :pedidos  DocEntry dos pedidos conferidos.
SELECT "DocEntry", "LineNum"
FROM "RDR1"
WHERE "DocEntry" IN (:pedidos)
    AND IFNULL("TargetType", -1) <> -1
