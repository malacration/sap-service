-- Revisao de status (Sanitizacao > Status de contratos): itens contratados x entrega liquida dos
-- contratos entregue/concluido que tiveram devolucao de entrega ou nota cancelada, em qualquer data.
-- Ao contrario de contratos-para-reabrir.sql (schedule, janela de 30 dias e so evento posterior a
-- ultima alteracao), aqui entram os casos antigos; quem decide e o operador, e o aplicar refaz a
-- conta pelo Service Layer (StatusContratoVendaFuturaService.entregas + Contrato.statusRegredido).
--
-- Entrega liquida = mesma regra de entregas(): OINV - ORIN do contrato, nao canceladas, sem
-- adiantamento no cabecalho (DpmAmntSC = 0) e sem linha copiada de adiantamento (BaseType 203).
-- O Kotlin descarta o contrato em que todos os itens fecham.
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
    SELECT n."U_venda_futura" AS "Contrato", l."ItemCode" AS "Item", l."Quantity" AS "Qtd"
    FROM "OINV" n
    INNER JOIN "INV1" l ON l."DocEntry" = n."DocEntry"
    INNER JOIN candidatos c ON c."DocEntry" = n."U_venda_futura"
    WHERE n."CANCELED" = 'N' AND n."DpmAmntSC" = 0
      AND NOT EXISTS (SELECT 1 FROM "INV1" a WHERE a."DocEntry" = n."DocEntry" AND a."BaseType" = 203)
    UNION ALL
    SELECT n."U_venda_futura", l."ItemCode", -l."Quantity"
    FROM "ORIN" n
    INNER JOIN "RIN1" l ON l."DocEntry" = n."DocEntry"
    INNER JOIN candidatos c ON c."DocEntry" = n."U_venda_futura"
    WHERE n."CANCELED" = 'N' AND n."DpmAmntSC" = 0
      AND NOT EXISTS (SELECT 1 FROM "RIN1" a WHERE a."DocEntry" = n."DocEntry" AND a."BaseType" = 203)
), entregue AS (
    SELECT "Contrato", "Item", SUM("Qtd") AS "Qtd" FROM movimentos GROUP BY "Contrato", "Item"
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
