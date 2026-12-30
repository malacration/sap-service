-- Quais destas ordens de carregamento ainda seguram os seus pedidos. Fechada ja faturou, Cancelada soltou os pedidos e a que Falhou
-- nao chegou a valer; status em branco conta como ativa.
-- :ordens  DocEntry das ordens conferidas.
SELECT "DocEntry"
FROM "@ORD_CARREGAMENTO"
WHERE "DocEntry" IN (:ordens)
    AND IFNULL("U_Status", '') NOT IN ('Fechado', 'Cancelado', 'Falhou')
