-- Por nota de entrega e item do contrato (:contrato): o faturado e o que e preciso para saber quanto dela ja voltou
-- (DevolvidoPorNotaService). Mesmas notas, devolucoes e condicoes de saldo-itens-contrato.sql, que faz a conta do contrato inteiro.
-- Copiado = devolvido com a nota como base; Conciliado = devolucao sem documento base conciliada com a nota;
-- DevolvidoNoContrato = todas as devolucoes do item, repetido em cada nota.
WITH notas AS (
    SELECT n."DocEntry" AS "Nota", n."DocDate" AS "Data", n."TransId", n."U_vf_estornada" AS "Marca",
           l."ItemCode" AS "Item", SUM(l."Quantity") AS "Faturado"
    FROM "OINV" n
    INNER JOIN "INV1" l ON l."DocEntry" = n."DocEntry"
    WHERE n."U_venda_futura" = :contrato AND n."CANCELED" = 'N' AND n."U_entrega_vf" = '1'
    GROUP BY n."DocEntry", n."DocDate", n."TransId", n."U_vf_estornada", l."ItemCode"
), devolucoes AS (
    SELECT n."DocEntry" AS "Devolucao", n."TransId", l."ItemCode" AS "Item", l."BaseType", l."BaseEntry", l."Quantity"
    FROM "ORIN" n
    INNER JOIN "RIN1" l ON l."DocEntry" = n."DocEntry"
    WHERE n."U_venda_futura" = :contrato AND n."CANCELED" = 'N' AND l."BaseType" <> 203
), conciliadas AS (
    SELECT DISTINCT a."TransId" AS "TransNota", k."TransId" AS "TransDevolucao"
    FROM "ITR1" a
    INNER JOIN "OITR" o ON o."ReconNum" = a."ReconNum" AND o."Canceled" = 'N'
    INNER JOIN "ITR1" k ON k."ReconNum" = a."ReconNum"
    WHERE a."TransId" IN (SELECT "TransId" FROM notas)
      AND k."TransId" IN (
          SELECT d."TransId" FROM devolucoes d
          WHERE NOT EXISTS (SELECT 1 FROM "RIN1" b WHERE b."DocEntry" = d."Devolucao" AND b."BaseType" IN (13, 203)))
), copiado AS (
    SELECT "BaseEntry" AS "Nota", "Item", SUM("Quantity") AS "Qtd" FROM devolucoes WHERE "BaseType" = 13 GROUP BY "BaseEntry", "Item"
), conciliado AS (
    SELECT c."TransNota", d."Item", SUM(d."Quantity") AS "Qtd"
    FROM conciliadas c
    INNER JOIN devolucoes d ON d."TransId" = c."TransDevolucao"
    GROUP BY c."TransNota", d."Item"
), total AS (
    SELECT "Item", SUM("Quantity") AS "Qtd" FROM devolucoes GROUP BY "Item"
)
SELECT n."Nota", n."Item", n."Faturado", IFNULL(c."Qtd", 0) AS "Copiado", IFNULL(r."Qtd", 0) AS "Conciliado",
       CASE WHEN n."Marca" = 1 OR n."Nota" IN (SELECT "Nota" FROM copiado) OR n."TransId" IN (SELECT "TransNota" FROM conciliadas)
            THEN 1 ELSE 0 END AS "Voltou",
       IFNULL(t."Qtd", 0) AS "DevolvidoNoContrato"
FROM notas n
LEFT JOIN copiado c ON c."Nota" = n."Nota" AND c."Item" = n."Item"
LEFT JOIN conciliado r ON r."TransNota" = n."TransId" AND r."Item" = n."Item"
LEFT JOIN total t ON t."Item" = n."Item"
ORDER BY n."Data", n."Nota", n."Item"
