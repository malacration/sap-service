-- Boletos ainda cobráveis de parcelas de adiantamento de contrato que receberam PIX.
-- Só recebimentos gravados com a marca entram: os anteriores a ela ficam com o financeiro.
-- A situação vem da tabela do BankPlus, então a linha some quando ele confirma o cancelamento.
-- B."Status": 1 Gerado, 2 Remessa, 3 Confirmado (canceláveis); 4 Baixado, 5 Cancelado, 6 Rejeitado, 8 Baixa Descontado,
-- 11 Baixa Em Cartório, 14 Liquidado no Cartão (encerrados); 12 Aguardando Cancelamento.
-- "Aguardando" = o BankPlus já aceitou o cancelamento de todos os boletos da parcela e ainda não confirmou: não se pede de novo.
-- "Avisado" = o aviso já está no histórico do contrato.
-- "Revisar" = parcela com saldo ou boleto que não se cancela sozinho; sai da lista depois do aviso no histórico.
SELECT T."Adiantamento", T."Numero", T."Filial", T."Contrato", T."Parcela", MAX(T."Revisar") AS "Revisar",
       MIN(T."Aguardando") AS "Aguardando",
       MAX(CASE WHEN E."Code" IS NULL THEN 0 ELSE 1 END) AS "Avisado"
FROM (
    SELECT A."DocEntry" AS "Adiantamento", A."DocNum" AS "Numero", A."BPLId" AS "Filial",
           A."U_venda_futura" AS "Contrato", I."InstlmntID" AS "Parcela",
           CASE WHEN B."Status" <> 12 AND (I."InsTotal" - IFNULL(I."PaidToDate", 0) > 0 OR B."Status" NOT IN (1, 2, 3))
                THEN 1 ELSE 0 END AS "Revisar",
           CASE WHEN B."Status" = 12 THEN 1 ELSE 0 END AS "Aguardando"
    FROM "ORCT" P
    INNER JOIN "RCT2" L ON L."DocNum" = P."DocEntry" AND L."InvType" = 203
    INNER JOIN "ODPI" A ON A."DocEntry" = L."DocEntry"
    INNER JOIN "DPI6" I ON I."DocEntry" = A."DocEntry" AND I."InstlmntID" = L."InstId"
    INNER JOIN "IV_IB_BillOfExchange" B ON B."DocType" = 203 AND B."DocEntry" = A."DocEntry"
                                       AND B."InstallmentID" = I."InstlmntID"
    WHERE P."Canceled" = 'N' AND P."Comments" LIKE '%[PIX-BOLETO]%'
      AND A."CANCELED" = 'N' AND A."U_venda_futura" > 0
      AND (:adiantamento = 0 OR A."DocEntry" = :adiantamento)
      AND B."Status" NOT IN (4, 5, 6, 8, 11, 14)
) T
LEFT JOIN "@AR_CF_EVENTO" E ON E."Code" = 'PIX_BOLETO_REVISAR-' || T."Adiantamento" || '-' || T."Parcela" || '-C' || T."Contrato"
GROUP BY T."Adiantamento", T."Numero", T."Filial", T."Contrato", T."Parcela"
HAVING MAX(T."Revisar") = 0 OR MAX(CASE WHEN E."Code" IS NULL THEN 0 ELSE 1 END) = 0
ORDER BY T."Adiantamento", T."Parcela"
