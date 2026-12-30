-- Itens do contrato (:contrato) cuja entrega liquida difere do contratado, a mais ou a menos. Vazio = tudo entregue
-- (Contrato.tudoEntregue). As entregas e o limite da devolucao sao os de contratos-status-revisao.sql; um teste mantem as
-- duas consultas iguais. :apropriacao = item da nota de apropriacao.
WITH contratado AS (
    SELECT l."U_itemCode" AS "Item", SUM(l."U_quantity") AS "Qtd"
    FROM "@AR_CF_LINHA" l
    WHERE l."DocEntry" = :contrato
    GROUP BY l."U_itemCode"
), movimentos AS (
    SELECT n."U_venda_futura" AS "Contrato", l."ItemCode" AS "Item", l."Quantity" AS "Notas",
           CASE WHEN n."U_vf_estornada" = 1 OR EXISTS (
               SELECT 1 FROM "RIN1" b INNER JOIN "ORIN" d ON d."DocEntry" = b."DocEntry"
               WHERE b."BaseType" = 13 AND b."BaseEntry" = n."DocEntry" AND d."CANCELED" = 'N'
                 AND d."U_venda_futura" = n."U_venda_futura"
           ) OR EXISTS (
               SELECT 1 FROM "ITR1" a
               INNER JOIN "OITR" o ON o."ReconNum" = a."ReconNum" AND o."Canceled" = 'N'
               INNER JOIN "ITR1" k ON k."ReconNum" = a."ReconNum"
               INNER JOIN "ORIN" d ON d."TransId" = k."TransId"
               WHERE a."TransId" = n."TransId" AND d."CANCELED" = 'N' AND d."U_venda_futura" = n."U_venda_futura"
                 AND NOT EXISTS (SELECT 1 FROM "RIN1" b WHERE b."DocEntry" = d."DocEntry" AND b."BaseType" IN (13, 203))
           ) THEN l."Quantity" ELSE 0 END AS "Voltou", 0 AS "Devolvido"
    FROM "OINV" n
    INNER JOIN "INV1" l ON l."DocEntry" = n."DocEntry"
    WHERE n."U_venda_futura" = :contrato AND n."CANCELED" = 'N' AND n."U_entrega_vf" = '1'
      AND NOT EXISTS (SELECT 1 FROM "INV1" a WHERE a."DocEntry" = n."DocEntry" AND a."BaseType" = 203)
    UNION ALL
    SELECT n."U_venda_futura", l."ItemCode", 0, 0, l."Quantity"
    FROM "ORIN" n
    INNER JOIN "RIN1" l ON l."DocEntry" = n."DocEntry"
    WHERE n."U_venda_futura" = :contrato AND n."CANCELED" = 'N'
      AND (n."DpmAmntSC" = 0 OR NOT EXISTS (SELECT 1 FROM "RIN1" a WHERE a."DocEntry" = n."DocEntry" AND a."ItemCode" = :apropriacao))
      AND NOT EXISTS (SELECT 1 FROM "RIN1" a WHERE a."DocEntry" = n."DocEntry" AND a."BaseType" = 203)
), entregue AS (
    SELECT "Contrato", "Item", SUM("Notas") - LEAST(SUM("Devolvido"), SUM("Voltou")) AS "Qtd"
    FROM movimentos
    GROUP BY "Contrato", "Item"
), itens AS (
    SELECT "Item" FROM contratado
    UNION
    SELECT "Item" FROM entregue
)
SELECT i."Item", IFNULL(c."Qtd", 0) AS "Contratado", IFNULL(e."Qtd", 0) AS "Entregue"
FROM itens i
LEFT JOIN contratado c ON c."Item" = i."Item"
LEFT JOIN entregue e ON e."Item" = i."Item"
WHERE ABS(IFNULL(c."Qtd", 0) - IFNULL(e."Qtd", 0)) >= 0.0001
ORDER BY i."Item"
