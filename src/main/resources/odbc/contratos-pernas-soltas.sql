-- Pernas soltas dos contratos (:contratos) que nao aparecem nas notas ativas de integridade-contrato-venda-futura.sql. Quem junta as
-- duas e da o nome de cada problema e o PernasSoltasContratoService. "Documento" = numero para a tela.
--   CANCELADA_RECLASSIFICADA = nota de entrega cancelada com VFET/VFEC ativo ainda em aberto no cliente ou na redutora (mesmo alvo de
--     reclassificacao-nota-cancelada.sql e sanitizacao-contratos-candidatos.sql; a que alguem ja conciliou a mao esta fechada);
--   CANCELADA_APROPRIADA = nota de entrega cancelada com apropriacao ativa: o adiantamento continua consumido;
--   ADIANTAMENTO_DEVOLVIDO = adiantamento devolvido e ainda vinculado (diagnostico-vf-q7-odpi-devolvido-vinculado.sql);
--   DEVOLVIDA_SEM_BASE = nota conciliada com uma devolucao sem documento base, mesmo a que nao aponta para o contrato (como em
--     correcao-pendencias-documentos.sql; contrato 414), com VFET/VFEC em aberto;
--   DEVOLVIDA_SEM_ESTORNO = nota com VFET/VFEC em aberto e devolucao ativa que nao tem VFDV ativo em conta nenhuma do cliente.
--     Sem nada em aberto a baixa ja foi feita de outro jeito (contratos 93 e 177, reconciliacao interna) e o estorno seria o segundo.
--     Nao e a coluna Estornos de integridade-contrato-venda-futura.sql, que so conta VFDV com linha na redutora: o que foi lancado
--     em outra conta do cliente existe, e dizer que falta levaria alguem a lancar o segundo;
--   LIVRE = quanto os adiantamentos quitados do contrato ainda tem sem uso, em "Valor" (nao e problema; serve de comparacao).
-- DocNum se repete entre series e filiais: lancamento so entra com linha do cliente na filial da nota.
WITH nota AS (
    SELECT n."U_venda_futura" AS "Contrato", n."DocEntry", n."DocNum", n."TransId", n."CardCode", n."BPLId", n."CANCELED"
    FROM "OINV" n
    WHERE n."U_venda_futura" IN (:contratos) AND n."U_entrega_vf" = '1' AND n."CANCELED" IN ('N', 'Y')
), aberta AS (
    SELECT DISTINCT n."DocEntry"
    FROM nota n
    INNER JOIN "OJDT" j ON j."Ref1" = TO_NVARCHAR(n."DocNum") AND j."TransCode" IN ('VFET', 'VFEC')
    INNER JOIN "JDT1" x ON x."TransId" = j."TransId" AND x."ShortName" = n."CardCode" AND x."BPLId" = n."BPLId"
    WHERE COALESCE(j."StornoToTr", 0) = 0
      AND NOT EXISTS (SELECT 1 FROM "OJDT" e WHERE e."StornoToTr" = j."TransId")
      AND (x."BalDueDeb" <> 0 OR x."BalDueCred" <> 0)
)
SELECT n."Contrato", 'CANCELADA_RECLASSIFICADA' AS "Tipo", n."DocNum" AS "Documento", 0 AS "Valor"
FROM nota n
INNER JOIN aberta a ON a."DocEntry" = n."DocEntry"
WHERE n."CANCELED" = 'Y'
UNION ALL
SELECT DISTINCT n."Contrato", 'CANCELADA_APROPRIADA', n."DocNum", 0
FROM nota n
INNER JOIN "OINV" p ON p."U_TX_DocEntryRef" = n."DocEntry" AND p."CANCELED" = 'N'
WHERE n."CANCELED" = 'Y' AND EXISTS (SELECT 1 FROM "INV9" s WHERE s."DocEntry" = p."DocEntry")
UNION ALL
SELECT DISTINCT n."Contrato", 'DEVOLVIDA_SEM_BASE', n."DocNum", 0
FROM nota n
INNER JOIN aberta a ON a."DocEntry" = n."DocEntry"
INNER JOIN "ITR1" i ON i."TransId" = n."TransId"
INNER JOIN "OITR" o ON o."ReconNum" = i."ReconNum" AND o."Canceled" = 'N'
INNER JOIN "ITR1" k ON k."ReconNum" = i."ReconNum"
INNER JOIN "ORIN" d ON d."TransId" = k."TransId" AND d."CANCELED" = 'N'
WHERE n."CANCELED" = 'N'
  AND NOT EXISTS (SELECT 1 FROM "RIN1" b WHERE b."DocEntry" = d."DocEntry" AND b."BaseType" IN (13, 203))
UNION ALL
SELECT n."Contrato", 'DEVOLVIDA_SEM_ESTORNO', n."DocNum", 0
FROM nota n
INNER JOIN aberta a ON a."DocEntry" = n."DocEntry"
WHERE n."CANCELED" = 'N'
  AND EXISTS (
      SELECT 1 FROM "RIN1" b
      INNER JOIN "ORIN" d ON d."DocEntry" = b."DocEntry" AND d."CANCELED" = 'N'
      WHERE b."BaseType" = 13 AND b."BaseEntry" = n."DocEntry" AND NOT EXISTS (
          SELECT 1 FROM "OJDT" j
          INNER JOIN "JDT1" x ON x."TransId" = j."TransId" AND x."ShortName" = n."CardCode" AND x."BPLId" = n."BPLId"
          WHERE j."Ref1" = TO_NVARCHAR(d."DocNum") AND j."TransCode" = 'VFDV' AND j."Memo" LIKE '%NF Num ' || TO_NVARCHAR(d."DocNum")
            AND COALESCE(j."StornoToTr", 0) = 0
            AND NOT EXISTS (SELECT 1 FROM "OJDT" e WHERE e."StornoToTr" = j."TransId")))
UNION ALL
SELECT DISTINCT d."U_venda_futura", 'ADIANTAMENTO_DEVOLVIDO', d."DocNum", 0
FROM "ODPI" d
INNER JOIN "RIN1" r ON r."BaseType" = 203 AND r."BaseEntry" = d."DocEntry"
INNER JOIN "ORIN" o ON o."DocEntry" = r."DocEntry" AND o."CANCELED" = 'N'
WHERE d."U_venda_futura" IN (:contratos)
UNION ALL
SELECT d."U_venda_futura", 'LIVRE', 0, SUM(d."DocTotal" - IFNULL(d."DpmAppl", 0))
FROM "ODPI" d
WHERE d."U_venda_futura" IN (:contratos) AND d."CANCELED" = 'N' AND d."DocStatus" = 'C'
  AND NOT EXISTS (SELECT 1 FROM "RIN1" r INNER JOIN "ORIN" o ON o."DocEntry" = r."DocEntry" AND o."CANCELED" = 'N'
      WHERE r."BaseType" = 203 AND r."BaseEntry" = d."DocEntry")
GROUP BY d."U_venda_futura"
