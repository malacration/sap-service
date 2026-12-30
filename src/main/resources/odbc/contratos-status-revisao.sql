-- Revisao de status (Sanitizacao > Status de contratos): itens contratados x entrega liquida dos
-- contratos entregue/concluido que tiveram devolucao de entrega ou nota cancelada, em qualquer data.
-- Quem decide e o operador, e o aplicar refaz a conta pelo Service Layer (StatusContratoVendaFuturaService.entregas + Contrato.statusRegredido).
--
-- Entrega liquida = mesma regra de entregas(): notas de entrega (U_entrega_vf = 1) menos devolucoes do contrato, nao
-- canceladas; fora a devolucao de adiantamento (BaseType 203) e a da nota de apropriacao (com saque, item :apropriacao).
-- A devolucao so conta ate a quantidade das notas que voltaram (marcadas em U_vf_estornada, base de uma devolucao ou
-- conciliadas com uma devolucao sem documento base): ha devolucao antiga lancada em dobro (contrato 159) e nota devolvida
-- que nunca foi marcada (394, 745) nem copiada para a devolucao (100).
-- O Kotlin descarta o contrato em que nao falta entregar nada.
WITH candidatos AS (
    SELECT vf."DocEntry", vf."DocNum", vf."U_cardCode", vf."U_cardName", vf."U_filial", vf."U_status"
    FROM "@AR_CONTRATO_FUTURO" vf
    WHERE vf."U_status" IN ('entregue', 'concluido')
      AND (
        EXISTS (
            SELECT 1 FROM "ORIN" d
            WHERE d."U_venda_futura" = vf."DocEntry" AND d."CANCELED" = 'N'
              AND NOT EXISTS (SELECT 1 FROM "RIN1" a WHERE a."DocEntry" = d."DocEntry" AND a."BaseType" = 203)
        )
        OR EXISTS (
            SELECT 1 FROM "OINV" n
            WHERE n."U_venda_futura" = vf."DocEntry" AND n."CANCELED" = 'Y'
        )
      )
), contratado AS (
    SELECT l."DocEntry" AS "Contrato", l."U_itemCode" AS "Item", SUM(l."U_quantity") AS "Qtd"
    FROM "@AR_CF_LINHA" l
    INNER JOIN candidatos c ON c."DocEntry" = l."DocEntry"
    GROUP BY l."DocEntry", l."U_itemCode"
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
    INNER JOIN candidatos c ON c."DocEntry" = n."U_venda_futura"
    WHERE n."CANCELED" = 'N' AND n."U_entrega_vf" = '1'
      AND NOT EXISTS (SELECT 1 FROM "INV1" a WHERE a."DocEntry" = n."DocEntry" AND a."BaseType" = 203)
    UNION ALL
    SELECT n."U_venda_futura", l."ItemCode", 0, 0, l."Quantity"
    FROM "ORIN" n
    INNER JOIN "RIN1" l ON l."DocEntry" = n."DocEntry"
    INNER JOIN candidatos c ON c."DocEntry" = n."U_venda_futura"
    WHERE n."CANCELED" = 'N'
      AND (n."DpmAmntSC" = 0 OR NOT EXISTS (SELECT 1 FROM "RIN1" a WHERE a."DocEntry" = n."DocEntry" AND a."ItemCode" = :apropriacao))
      AND NOT EXISTS (SELECT 1 FROM "RIN1" a WHERE a."DocEntry" = n."DocEntry" AND a."BaseType" = 203)
), entregue AS (
    SELECT "Contrato", "Item", SUM("Notas") - LEAST(SUM("Devolvido"), SUM("Voltou")) AS "Qtd"
    FROM movimentos
    GROUP BY "Contrato", "Item"
), itens AS (
    SELECT "Contrato", "Item" FROM contratado
    UNION
    SELECT "Contrato", "Item" FROM entregue
)
SELECT
    c."DocEntry", c."DocNum", c."U_cardCode" AS "Cliente", c."U_cardName" AS "Nome",
    c."U_filial" AS "Filial", c."U_status" AS "Status", i."Item",
    IFNULL(ct."Qtd", 0) AS "Contratado", IFNULL(e."Qtd", 0) AS "Entregue"
FROM candidatos c
INNER JOIN itens i ON i."Contrato" = c."DocEntry"
LEFT JOIN contratado ct ON ct."Contrato" = i."Contrato" AND ct."Item" = i."Item"
LEFT JOIN entregue e ON e."Contrato" = i."Contrato" AND e."Item" = i."Item"
ORDER BY c."DocEntry", i."Item"
