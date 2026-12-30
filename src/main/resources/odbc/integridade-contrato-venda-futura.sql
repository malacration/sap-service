-- Situacao de cada nota de entrega ativa do contrato (:contrato; um ou varios) na conta redutora (:conta), para a conferencia de
-- integridade antes de reapropriar o saldo de uma devolucao feita no SAP (IntegridadeContratoVendaFutura) e para as pernas soltas
-- da lista de contratos (PernasSoltasContratoService).
--   Devolvido / Devolucoes = ORINs ativas baseadas na nota; Estornos = VFDV ativos delas com linha na redutora;
--   Apropriado / Apropriacoes = apropriacoes ativas (OINV com INV9 e U_TX_DocEntryRef = nota), menos o saque que uma ORIN
--   ativa delas devolveu (RIN9): a que voltou inteira nao conta (contrato 22, apropriacao 54604), mas o que ela ainda tiver
--   em aberto na redutora continua em Debito / Credito;
--   Reclassificacoes = VFET/VFEC ativos da nota; Debito / Credito = saldo em aberto na redutora do cliente.
-- DocNum se repete entre series e filiais: lancamento so entra com linha do cliente na filial da nota, e lancamento
-- estornado (ou o proprio estorno) fica de fora.
WITH
nota AS (
    SELECT n."U_venda_futura" AS "Contrato", n."DocEntry", TO_NVARCHAR(n."DocNum") AS "DocNum", n."CardCode", n."BPLId", n."DocTotal"
    FROM OINV n
    WHERE n."U_venda_futura" IN (:contrato) AND n."U_entrega_vf" = '1' AND n."CANCELED" = 'N'
),
devolucao AS (
    SELECT DISTINCT b."BaseEntry" AS "Nota", d."DocEntry", TO_NVARCHAR(d."DocNum") AS "DocNum", d."DocTotal"
    FROM ORIN d
    INNER JOIN RIN1 b ON b."DocEntry" = d."DocEntry" AND b."BaseType" = 13
    INNER JOIN nota n ON n."DocEntry" = b."BaseEntry"
    WHERE d."CANCELED" = 'N'
),
apropriacao AS (
    SELECT a."U_TX_DocEntryRef" AS "Nota", a."DocEntry", a."TransId", SUM(s."DrawnSum") AS "Valor"
    FROM OINV a
    INNER JOIN INV9 s ON s."DocEntry" = a."DocEntry"
    INNER JOIN nota n ON n."DocEntry" = a."U_TX_DocEntryRef"
    WHERE a."CANCELED" = 'N'
    GROUP BY a."U_TX_DocEntryRef", a."DocEntry", a."TransId"
),
saque_devolvido AS (
    SELECT o."Apropriacao", SUM(r."DrawnSum") AS "Valor"
    FROM (
        SELECT DISTINCT b."BaseEntry" AS "Apropriacao", b."DocEntry"
        FROM RIN1 b
        INNER JOIN ORIN d ON d."DocEntry" = b."DocEntry" AND d."CANCELED" = 'N'
        INNER JOIN apropriacao a ON a."DocEntry" = b."BaseEntry"
        WHERE b."BaseType" = 13
    ) o
    INNER JOIN RIN9 r ON r."DocEntry" = o."DocEntry"
    GROUP BY o."Apropriacao"
),
lancamento AS (
    SELECT 'VFET' AS "Origem", n."DocEntry" AS "Nota", j."TransId"
    FROM nota n INNER JOIN OJDT j ON j."Ref1" = n."DocNum" AND j."TransCode" IN ('VFET', 'VFEC')
    UNION
    SELECT 'VFDV', d."Nota", j."TransId"
    FROM devolucao d INNER JOIN OJDT j ON j."Ref1" = d."DocNum" AND j."TransCode" = 'VFDV' AND j."Memo" LIKE '%NF Num ' || d."DocNum"
    UNION
    SELECT 'APROPRIACAO', a."Nota", a."TransId" FROM apropriacao a
    UNION
    SELECT 'EXTRA', n."DocEntry", j."TransId"
    FROM nota n INNER JOIN OJDT j ON j."Ref1" = n."DocNum" AND j."TransCode" = 'AROU'
        AND (j."Memo" LIKE 'Sobra adt NF %' OR j."Memo" LIKE 'Ajuste de spread na baixa manual%' OR j."Memo" LIKE 'Estorno lanc %')
),
partida AS (
    SELECT l."Origem", l."Nota", l."TransId", SUM(x."BalDueDeb") AS "Debito", SUM(x."BalDueCred") AS "Credito"
    FROM lancamento l
    INNER JOIN nota n ON n."DocEntry" = l."Nota"
    INNER JOIN OJDT j ON j."TransId" = l."TransId" AND j."StornoToTr" IS NULL
    INNER JOIN JDT1 x ON x."TransId" = l."TransId" AND x."Account" = :conta
        AND x."ShortName" = n."CardCode" AND x."BPLId" = n."BPLId"
    WHERE NOT EXISTS (SELECT 1 FROM OJDT r WHERE r."StornoToTr" = l."TransId")
    GROUP BY l."Origem", l."Nota", l."TransId"
),
saldo AS (
    SELECT p."Nota", SUM(p."Debito") AS "Debito", SUM(p."Credito") AS "Credito",
        SUM(CASE WHEN p."Origem" = 'VFET' THEN 1 ELSE 0 END) AS "Reclassificacoes",
        SUM(CASE WHEN p."Origem" = 'VFDV' THEN 1 ELSE 0 END) AS "Estornos"
    FROM partida p GROUP BY p."Nota"
),
devolvido AS (
    SELECT d."Nota", SUM(d."DocTotal") AS "Valor", COUNT(*) AS "Quantidade" FROM devolucao d GROUP BY d."Nota"
),
apropriado AS (
    SELECT a."Nota", SUM(a."Valor" - COALESCE(v."Valor", 0)) AS "Valor", COUNT(*) AS "Quantidade"
    FROM apropriacao a
    LEFT JOIN saque_devolvido v ON v."Apropriacao" = a."DocEntry"
    WHERE a."Valor" - COALESCE(v."Valor", 0) > 0
    GROUP BY a."Nota"
)
SELECT
    n."Contrato" AS "Contrato",
    n."DocEntry" AS "Nota",
    n."DocNum" AS "DocNum",
    n."DocTotal" AS "Total",
    COALESCE(d."Valor", 0) AS "Devolvido",
    COALESCE(d."Quantidade", 0) AS "Devolucoes",
    COALESCE(a."Valor", 0) AS "Apropriado",
    COALESCE(a."Quantidade", 0) AS "Apropriacoes",
    COALESCE(s."Reclassificacoes", 0) AS "Reclassificacoes",
    COALESCE(s."Estornos", 0) AS "Estornos",
    COALESCE(s."Debito", 0) AS "Debito",
    COALESCE(s."Credito", 0) AS "Credito"
FROM nota n
LEFT JOIN devolvido d ON d."Nota" = n."DocEntry"
LEFT JOIN apropriado a ON a."Nota" = n."DocEntry"
LEFT JOIN saldo s ON s."Nota" = n."DocEntry"
ORDER BY n."DocEntry"
