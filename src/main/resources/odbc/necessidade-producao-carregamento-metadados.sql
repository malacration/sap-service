-- Diz, por parte, se o banco tem o que as consultas de Em carregamento leem. So le o dicionario do SAP; sem binds.
--   Pedido = 1: tabela ORD_CARREGAMENTO, RDR1.U_ORD_CARREGAMENTO e @ORD_CARREGAMENTO.U_Status
--              (CTE EM_CARREG_PEDIDO e necessidade-producao-em-carregamento-pedido.sql).
--   Nota = 1: o mesmo U_Status/ORD_CARREGAMENTO mais a tabela ORD_CRG_LINHA e @ORD_CRG_LINHA.U_baseType,
--             U_docEntryFatura, U_baseLine e U_qtdRetirada (CTEs RETIRADA_NOTA/ALOCADO_NOTA/EM_CARREG_NOTA e
--             necessidade-producao-em-carregamento-nota.sql).
-- A parte da nota nao exige RDR1.U_ORD_CARREGAMENTO: ela nao le o pedido.
SELECT
    CASE
        WHEN
            (SELECT COUNT(*) FROM OUTB WHERE "TableName" = 'ORD_CARREGAMENTO') = 1
            AND (
                SELECT COUNT(*) FROM CUFD
                WHERE
                    ("TableID" = 'RDR1' AND "AliasID" = 'ORD_CARREGAMENTO')
                    OR ("TableID" = '@ORD_CARREGAMENTO' AND "AliasID" = 'Status')
            ) = 2
        THEN 1
        ELSE 0
    END AS "Pedido",
    CASE
        WHEN
            (SELECT COUNT(*) FROM OUTB WHERE "TableName" IN ('ORD_CARREGAMENTO', 'ORD_CRG_LINHA')) = 2
            AND (
                SELECT COUNT(*) FROM CUFD
                WHERE
                    ("TableID" = '@ORD_CARREGAMENTO' AND "AliasID" = 'Status')
                    OR ("TableID" = '@ORD_CRG_LINHA' AND "AliasID" IN ('baseType', 'docEntryFatura', 'baseLine', 'qtdRetirada'))
            ) = 5
        THEN 1
        ELSE 0
    END AS "Nota"
FROM DUMMY
