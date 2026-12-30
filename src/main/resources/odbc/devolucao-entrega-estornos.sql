-- Devolucoes (ORIN nao canceladas) copiadas da nota de entrega e quanto cada uma ja estornou da reclassificacao (VFDV
-- ativo na conta redutora, :conta). "Notas" = notas de base da devolucao; mais de uma nao permite rateio por nota.
-- O VFDV e achado pela mesma chave de devolucao-entrega-partidas-redutora.sql.
SELECT
    d."DocEntry" AS "Devolucao",
    n."DocTotal" AS "TotalNota",
    (SELECT COUNT(DISTINCT b."BaseEntry") FROM RIN1 b WHERE b."DocEntry" = d."DocEntry" AND b."BaseType" = 13) AS "Notas",
    COALESCE((
        SELECT SUM(l."Credit")
        FROM OJDT e
        INNER JOIN JDT1 l ON l."TransId" = e."TransId"
        WHERE e."Ref1" = TO_NVARCHAR(d."DocNum")
            AND e."TransCode" = 'VFDV'
            AND e."Memo" LIKE '%NF Num ' || TO_NVARCHAR(d."DocNum")
            AND e."StornoToTr" IS NULL
            AND NOT EXISTS (SELECT 1 FROM OJDT r WHERE r."StornoToTr" = e."TransId")
            AND l."Account" = :conta
            AND l."ShortName" = n."CardCode"
            AND l."BPLId" = n."BPLId"
    ), 0) AS "Estornado"
FROM OINV n
INNER JOIN ORIN d ON d."CardCode" = n."CardCode" AND d."CANCELED" = 'N'
WHERE n."DocEntry" = :nota
    AND EXISTS (SELECT 1 FROM RIN1 b WHERE b."DocEntry" = d."DocEntry" AND b."BaseType" = 13 AND b."BaseEntry" = n."DocEntry")
