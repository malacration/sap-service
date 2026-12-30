-- Ultima cotacao e ultimo pedido que existem no SAP. Lido antes de criar o documento de uma autorizacao: se a resposta se perder,
-- o que entrou depois disto pode ser ele (AutorizacaoService).
SELECT (SELECT IFNULL(MAX(c."DocEntry"), 0) FROM "OQUT" c) AS "Cotacao",
       (SELECT IFNULL(MAX(p."DocEntry"), 0) FROM "ORDR" p) AS "Pedido"
FROM DUMMY
