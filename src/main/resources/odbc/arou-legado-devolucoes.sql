-- Devolucoes a que um AROU antigo pertence. O AROU antigo so guarda o numero da apropriacao; a dona e a devolucao
-- da mesma nota cujo adiantamento (ODPI."U_TX_DocEntryRef" = ORIN) esta conciliado com ele em conciliacao ativa.
SELECT DISTINCT devolucao."DocEntry" AS "Devolucao"
FROM OINV apropriacao
INNER JOIN RIN1 linha ON linha."BaseType" = 13 AND linha."BaseEntry" = apropriacao."U_TX_DocEntryRef"
INNER JOIN ORIN devolucao ON devolucao."DocEntry" = linha."DocEntry" AND devolucao."CANCELED" = 'N'
INNER JOIN ODPI adiantamento ON adiantamento."U_TX_DocEntryRef" = devolucao."DocEntry"
    AND adiantamento."CardCode" = devolucao."CardCode" AND adiantamento."CANCELED" = 'N'
INNER JOIN ITR1 lado ON lado."SrcObjTyp" = '203' AND lado."SrcObjAbs" = adiantamento."DocEntry"
INNER JOIN OITR conciliacao ON conciliacao."ReconNum" = lado."ReconNum" AND conciliacao."Canceled" = 'N'
INNER JOIN ITR1 outro ON outro."ReconNum" = conciliacao."ReconNum" AND outro."SrcObjTyp" = '30' AND outro."SrcObjAbs" = :arou
WHERE apropriacao."DocEntry" = :apropriacao
