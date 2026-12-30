-- Saldo de cada item do contrato: contratado, entregue (liquido de devolucao) e reservado em retirada que ainda nao
-- virou nota (cotacao e pedido abertos, so a quantidade em aberto da linha).
-- Entrega = nota com U_entrega_vf = 1, inclusive a que sacou o adiantamento direto; a nota de apropriacao tem 0.
-- A devolucao so conta ate a quantidade das notas que voltaram: marcadas em U_vf_estornada, base de uma devolucao do mesmo
-- contrato ou conciliadas com uma devolucao dele sem documento base (como em contratos-status-revisao.sql). Ha devolucao
-- antiga lancada em dobro (contrato 159), que criava um saldo que nao existe, e nota devolvida que nunca foi marcada
-- (contratos 369, 717 e 745), nem copiada para a devolucao (contrato 100).
WITH contratado AS (
    SELECT l."U_itemCode" AS "Item", SUM(l."U_quantity") AS "Qtd"
    FROM "@AR_CF_LINHA" l
    WHERE l."DocEntry" = :contrato
    GROUP BY l."U_itemCode"
), movimentos AS (
    SELECT l."ItemCode" AS "Item", l."Quantity" AS "Notas",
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
           ) THEN l."Quantity" ELSE 0 END AS "Voltou", 0 AS "Devolvido", 0 AS "Reservado"
    FROM "OINV" n
    INNER JOIN "INV1" l ON l."DocEntry" = n."DocEntry"
    WHERE n."U_venda_futura" = :contrato AND n."CANCELED" = 'N' AND n."U_entrega_vf" = '1'
    UNION ALL
    SELECT l."ItemCode", 0, 0, l."Quantity", 0
    FROM "ORIN" n
    INNER JOIN "RIN1" l ON l."DocEntry" = n."DocEntry"
    WHERE n."U_venda_futura" = :contrato AND n."CANCELED" = 'N' AND l."BaseType" <> 203
    UNION ALL
    SELECT l."ItemCode", 0, 0, 0, l."OpenQty"
    FROM "OQUT" n
    INNER JOIN "QUT1" l ON l."DocEntry" = n."DocEntry"
    WHERE n."U_venda_futura" = :contrato AND n."CANCELED" = 'N' AND n."DocStatus" = 'O' AND l."LineStatus" = 'O'
    UNION ALL
    SELECT l."ItemCode", 0, 0, 0, l."OpenQty"
    FROM "ORDR" n
    INNER JOIN "RDR1" l ON l."DocEntry" = n."DocEntry"
    WHERE n."U_venda_futura" = :contrato AND n."CANCELED" = 'N' AND n."DocStatus" = 'O' AND l."LineStatus" = 'O'
), somado AS (
    SELECT "Item", SUM("Notas") - LEAST(SUM("Devolvido"), SUM("Voltou")) AS "Entregue", SUM("Reservado") AS "Reservado"
    FROM movimentos
    GROUP BY "Item"
)
SELECT c."Item", c."Qtd" AS "Contratado", IFNULL(s."Entregue", 0) AS "Entregue", IFNULL(s."Reservado", 0) AS "Reservado"
FROM contratado c
LEFT JOIN somado s ON s."Item" = c."Item"
ORDER BY c."Item"
