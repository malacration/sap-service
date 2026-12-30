-- Ultima cotacao e ultima autorizacao que existem no SAP. Lido antes de criar uma retirada: se a resposta se perder, o que
-- entrou depois disto pode ser ela (RetiradaComChave).
SELECT (SELECT IFNULL(MAX(c."DocEntry"), 0) FROM "OQUT" c) AS "Cotacao",
       (SELECT IFNULL(MAX(a."DocEntry"), 0) FROM "@AUTORIZACAO" a) AS "Autorizacao"
FROM DUMMY
