-- A devolucao (:devolucao) devolveu adiantamento que a propria nota de entrega tinha sacado? Uma linha por nota de origem.
--   SaqueNota = INV9 da nota; SaqueDevolvido = RIN9 da devolucao; Reclassificacoes = VFET/VFEC ativos da nota, com
--   linha do cliente na filial dela (o DocNum se repete entre series e filiais).
SELECT
    n."DocEntry" AS "Nota",
    n."DocTotal" AS "TotalNota",
    d."DocTotal" AS "TotalDevolucao",
    COALESCE((SELECT SUM(s."DrawnSum") FROM INV9 s WHERE s."DocEntry" = n."DocEntry"), 0) AS "SaqueNota",
    COALESCE((SELECT SUM(r."DrawnSum") FROM RIN9 r WHERE r."DocEntry" = d."DocEntry"), 0) AS "SaqueDevolvido",
    (SELECT COUNT(*) FROM OJDT j
        WHERE j."Ref1" = TO_NVARCHAR(n."DocNum") AND j."TransCode" IN ('VFET', 'VFEC') AND j."StornoToTr" IS NULL
            AND NOT EXISTS (SELECT 1 FROM OJDT e WHERE e."StornoToTr" = j."TransId")
            AND EXISTS (SELECT 1 FROM JDT1 l WHERE l."TransId" = j."TransId" AND l."ShortName" = n."CardCode"
                AND l."BPLId" = n."BPLId")) AS "Reclassificacoes"
FROM ORIN d
INNER JOIN (SELECT DISTINCT "DocEntry", "BaseEntry" FROM RIN1 WHERE "BaseType" = 13) b ON b."DocEntry" = d."DocEntry"
INNER JOIN OINV n ON n."DocEntry" = b."BaseEntry"
WHERE d."DocEntry" = :devolucao
