-- Adiantamento de pedido com PIX emitido, em aberto, cujo valor o financeiro já recebeu à mão na nota (decisão do usuário de 2026-12-29:
-- só registrar e tirar o PIX da rotina). Devolve o recebimento; sem linha, o adiantamento segue o caminho normal.
-- Condição estrita de propósito, porque quem casa aqui não é mais consultado no banco nem devolvido:
--   adiantamento sem recebimento, abatimento ou devolução, e o único em aberto do pedido (com dois não se sabe qual foi pago);
--   todas as notas ativas do pedido quitadas, somando o valor do adiantamento;
--   um recebimento ativo, do mesmo valor, aplicado inteiro nessas notas e sem U_pix_reference (o portal sempre grava).
-- Recebimento cancelado: a linha some e o adiantamento volta para a rotina.
-- Parte das notas do pedido, e não dos recebimentos: procurar o recebimento pelo valor passa do tempo limite do sap-odbc.
WITH NOTAS AS (
    SELECT DISTINCT N."DocEntry", N."DocTotal", IFNULL(N."PaidToDate", 0) AS "Pago"
    FROM "ODPI" D
    INNER JOIN "INV1" L ON L."BaseType" = 17 AND L."BaseEntry" = D."U_TX_DocEntryRef"
    INNER JOIN "OINV" N ON N."DocEntry" = L."DocEntry" AND N."CANCELED" = 'N'
    WHERE D."DocEntry" = :adiantamento AND D."U_TX_DocTypeRef" = 17 AND D."U_TX_DocEntryRef" > 0
), APLICADO AS (
    SELECT R."DocNum" AS "Recebimento", SUM(R."SumApplied") AS "Valor"
    FROM NOTAS N
    INNER JOIN "RCT2" R ON R."InvType" = 13 AND R."DocEntry" = N."DocEntry"
    GROUP BY R."DocNum"
)
SELECT P."DocEntry" AS "Recebimento", P."DocNum" AS "Numero"
FROM APLICADO A
INNER JOIN "ORCT" P ON P."DocEntry" = A."Recebimento"
INNER JOIN "ODPI" D ON D."DocEntry" = :adiantamento
WHERE P."Canceled" = 'N' AND IFNULL(P."U_pix_reference", '') = ''
  AND P."DocTotal" = D."DocTotal" AND A."Valor" = D."DocTotal"
  AND D."DocStatus" = 'O' AND D."CANCELED" = 'N' AND D."DocTotal" > 0
  AND IFNULL(D."U_venda_futura", 0) = 0
  AND IFNULL(D."PaidToDate", 0) = 0 AND IFNULL(D."DpmAppl", 0) = 0
  AND (SELECT SUM(N."DocTotal") FROM NOTAS N) = D."DocTotal"
  AND NOT EXISTS (SELECT 1 FROM NOTAS N WHERE N."DocTotal" <> N."Pago")
  AND EXISTS (SELECT 1 FROM "DPI6" I WHERE I."DocEntry" = D."DocEntry" AND IFNULL(I."U_pix_reference", '') <> '')
  AND NOT EXISTS (SELECT 1 FROM "RIN1" L INNER JOIN "ORIN" C ON C."DocEntry" = L."DocEntry"
                  WHERE L."BaseType" = 203 AND L."BaseEntry" = D."DocEntry" AND C."CANCELED" = 'N')
  AND NOT EXISTS (SELECT 1 FROM "ODPI" O
                  WHERE O."U_TX_DocTypeRef" = 17 AND O."U_TX_DocEntryRef" = D."U_TX_DocEntryRef"
                    AND O."DocEntry" <> D."DocEntry" AND O."DocStatus" = 'O' AND O."CANCELED" = 'N')
ORDER BY P."DocEntry"
