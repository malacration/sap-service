-- Documentos ativos ligados as notas de entrega (:notas) e adiantamentos (:adiantamentos) da lista fixa de correcoes
-- (CatalogoCorrecoes). Uma consulta para a lista inteira. A previa compara este retrato com o esperado: documento
-- novo, cancelado ou com outro valor recusa a correcao.
--   NOTA_CANCELADA = a nota da lista que esta cancelada no SAP: a apropriacao e o VFEC dela podem ter continuado ativos;
--   NOTA / ORIN / APROPRIACAO / SAQUE (adiantamento sacado; "TransId" = DocEntry da apropriacao);
--   VFET, VFEC = reclassificacao da nota (Ref1 = DocNum; o codigo que vale, nao o rotulo); VFDV = estorno de cada devolucao (Ref1 = DocNum da ORIN);
--   AROU = recredito antigo (Ref1 = apropriacao, mesmo cancelada, ou a devolucao);
--   ORIN sem documento base (devolucao avulsa) entra quando esta conciliada com a propria nota;
--   "Marca" = U_vf_estornada da nota ou U_conciliar_automatico da devolucao (1 = ainda na fila da rotina);
--   RECREDITO = adiantamento emitido por uma devolucao da nota; ODPI = adiantamento da lista.
-- Lancamento so entra com linha do cliente na filial da nota: DocNum se repete entre series e filiais.
WITH
nota AS (
    SELECT n."DocEntry", n."DocNum", n."TransId", n."DocTotal", n."CardCode", n."BPLId", n."U_venda_futura", n."CANCELED",
        n."U_vf_estornada"
    FROM OINV n WHERE n."DocEntry" IN (:notas)
),
devolucao AS (
    SELECT DISTINCT d."DocEntry", d."DocNum", d."TransId", d."DocTotal", d."CardCode", d."U_venda_futura",
        d."U_conciliar_automatico", b."BaseEntry" AS "Nota"
    FROM ORIN d
    INNER JOIN RIN1 b ON b."DocEntry" = d."DocEntry" AND b."BaseType" = 13 AND b."BaseEntry" IN (:notas)
    WHERE d."CANCELED" = 'N'
    UNION
    SELECT d."DocEntry", d."DocNum", d."TransId", d."DocTotal", d."CardCode", d."U_venda_futura", d."U_conciliar_automatico", n."DocEntry"
    FROM nota n
    INNER JOIN ITR1 a ON a."TransId" = n."TransId"
    INNER JOIN OITR o ON o."ReconNum" = a."ReconNum" AND o."Canceled" = 'N'
    INNER JOIN ITR1 k ON k."ReconNum" = a."ReconNum"
    INNER JOIN ORIN d ON d."TransId" = k."TransId" AND d."CANCELED" = 'N'
    WHERE NOT EXISTS (SELECT 1 FROM RIN1 b WHERE b."DocEntry" = d."DocEntry" AND b."BaseType" = 13)
),
apropriacao AS (
    SELECT a."DocEntry", a."DocNum", a."TransId", a."DpmAmnt", a."CANCELED", a."U_TX_DocEntryRef" AS "Nota"
    FROM OINV a
    WHERE a."U_TX_DocEntryRef" IN (:notas) AND EXISTS (SELECT 1 FROM INV9 s WHERE s."DocEntry" = a."DocEntry")
),
lancamento AS (
    SELECT {{codigo-reclassificacao:j}} AS "Tipo", n."DocEntry" AS "Nota", j."TransId", j."Ref1", j."LocTotal"
    FROM nota n
    INNER JOIN OJDT j ON j."Ref1" = TO_NVARCHAR(n."DocNum") AND j."TransCode" IN ('VFET', 'VFEC')
    UNION
    SELECT j."TransCode", d."Nota", j."TransId", j."Ref1", j."LocTotal"
    FROM devolucao d
    INNER JOIN OJDT j ON j."Ref1" = TO_NVARCHAR(d."DocNum") AND (j."TransCode" = 'VFDV'
        OR (j."TransCode" = 'AROU' AND j."Memo" LIKE 'Baixa adiantamento devolucao VF%'))
    UNION
    SELECT j."TransCode", a."Nota", j."TransId", j."Ref1", j."LocTotal"
    FROM apropriacao a
    INNER JOIN OJDT j ON j."Ref1" = TO_NVARCHAR(a."DocNum") AND j."TransCode" = 'AROU'
        AND j."Memo" LIKE 'Baixa adiantamento com devolucao%'
)
SELECT 'NOTA' AS "Tipo", n."DocEntry" AS "Dono", n."DocEntry" AS "DocEntry", TO_NVARCHAR(n."DocNum") AS "DocNum",
    n."TransId" AS "TransId", n."DocTotal" AS "Valor", n."U_venda_futura" AS "Contrato",
    TO_NVARCHAR(n."U_vf_estornada") AS "Marca"
FROM nota n WHERE n."CANCELED" = 'N'
UNION ALL
SELECT 'NOTA_CANCELADA', n."DocEntry", n."DocEntry", TO_NVARCHAR(n."DocNum"), n."TransId", n."DocTotal", n."U_venda_futura",
    TO_NVARCHAR(n."U_vf_estornada")
FROM nota n WHERE n."CANCELED" = 'Y'
UNION ALL
SELECT 'ORIN', d."Nota", d."DocEntry", TO_NVARCHAR(d."DocNum"), d."TransId", d."DocTotal", d."U_venda_futura",
    TO_NVARCHAR(d."U_conciliar_automatico")
FROM devolucao d
UNION ALL
SELECT 'APROPRIACAO', a."Nota", a."DocEntry", TO_NVARCHAR(a."DocNum"), a."TransId", a."DpmAmnt", NULL, NULL
FROM apropriacao a WHERE a."CANCELED" = 'N'
UNION ALL
SELECT 'SAQUE', a."Nota", s."BaseAbs", TO_NVARCHAR(p."DocNum"), a."DocEntry", s."DrawnSum", p."U_venda_futura", NULL
FROM INV9 s
INNER JOIN apropriacao a ON a."DocEntry" = s."DocEntry" AND a."CANCELED" = 'N'
INNER JOIN ODPI p ON p."DocEntry" = s."BaseAbs"
UNION ALL
SELECT l."Tipo", l."Nota", l."TransId", l."Ref1", l."TransId", l."LocTotal", NULL, NULL
FROM lancamento l
INNER JOIN nota n ON n."DocEntry" = l."Nota"
INNER JOIN OJDT j ON j."TransId" = l."TransId" AND j."StornoToTr" IS NULL
WHERE NOT EXISTS (SELECT 1 FROM OJDT r WHERE r."StornoToTr" = l."TransId")
    AND EXISTS (SELECT 1 FROM JDT1 x WHERE x."TransId" = l."TransId" AND x."ShortName" = n."CardCode" AND x."BPLId" = n."BPLId")
UNION ALL
SELECT 'RECREDITO', d."Nota", p."DocEntry", TO_NVARCHAR(p."DocNum"), p."TransId", p."DocTotal", p."U_venda_futura", NULL
FROM ODPI p
INNER JOIN devolucao d ON d."DocEntry" = p."U_TX_DocEntryRef" AND d."CardCode" = p."CardCode"
WHERE p."CANCELED" = 'N'
UNION ALL
SELECT 'ODPI', p."DocEntry", p."DocEntry", TO_NVARCHAR(p."DocNum"), p."TransId", p."DocTotal", p."U_venda_futura", NULL
FROM ODPI p
WHERE p."DocEntry" IN (:adiantamentos) AND p."CANCELED" = 'N'
    AND NOT EXISTS (SELECT 1 FROM ORIN o INNER JOIN RIN1 r ON r."DocEntry" = o."DocEntry"
        WHERE o."CANCELED" = 'N' AND r."BaseType" = 203 AND r."BaseEntry" = p."DocEntry")
