-- Aba Adiantamentos do contrato numa consulta so: uma linha por parcela (DPI6) de cada adiantamento (ODPI).
-- As colunas ate "Devolvido" sao as de adiantamentos-contrato-classificacao.sql, com a mesma regra. "Recebimento",
-- "Devolucao" e "PaidToDate" seguem a view boletos-status.sql, usada no caminho do Service Layer.
SELECT D."DocEntry", D."DocNum", D."DocDate", D."DocDueDate", D."DocTotal", D."CANCELED" AS "Cancelado",
       D."DocStatus", COALESCE(P."Pago", 0) AS "Pago", COALESCE(P."PagamentosInvalidos", 0) AS "PagamentosInvalidos", COALESCE(D."DpmAppl", 0) AS "Apropriado", CASE WHEN D."DpmAppl" IS NULL THEN 1 ELSE 0 END AS "ApropriacoesInvalidas",
       CASE WHEN R."BaseEntry" IS NULL THEN 0 ELSE 1 END AS "Devolvido",
       CASE WHEN C."DocEntry" IS NULL THEN 0 ELSE 1 END AS "CreditoDevolucao",
       D."PaidToDate", P."Recebimento", R."Devolucao",
       I."InstlmntID" AS "InstallmentId", I."DueDate" AS "ParcelaVencimento", I."InsTotal" AS "ParcelaTotal",
       I."U_QrCodePix", I."U_pix_textContent", I."U_pix_link", I."U_pix_reference",
       I."U_pix_proxima_consulta_em", I."U_pix_consultar_ate"
FROM "ODPI" D
LEFT JOIN "DPI6" I ON I."DocEntry" = D."DocEntry"
LEFT JOIN (
    SELECT L."DocEntry", SUM(L."SumApplied") AS "Pago", MAX(P."DocEntry") AS "Recebimento",
           SUM(CASE WHEN L."SumApplied" IS NULL THEN 1 ELSE 0 END) AS "PagamentosInvalidos"
    FROM "RCT2" L INNER JOIN "ORCT" P ON P."DocEntry" = L."DocNum" AND P."Canceled" = 'N'
    WHERE L."InvType" = '203' GROUP BY L."DocEntry"
) P ON P."DocEntry" = D."DocEntry"
LEFT JOIN (
    SELECT L."BaseEntry", MAX(N."DocEntry") AS "Devolucao" FROM "RIN1" L
    INNER JOIN "ORIN" N ON N."DocEntry" = L."DocEntry" AND N."CANCELED" = 'N'
    WHERE L."BaseType" = 203 GROUP BY L."BaseEntry"
) R ON R."BaseEntry" = D."DocEntry"
LEFT JOIN "ORIN" C ON C."DocEntry" = D."U_TX_DocEntryRef" AND COALESCE(D."U_TX_DocTypeRef", 14) = 14
    AND C."U_venda_futura" = D."U_venda_futura"
WHERE D."U_venda_futura" = :idContrato
ORDER BY D."DocDueDate", D."DocEntry", I."InstlmntID"
