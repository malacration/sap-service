-- O modo sem referência só aceita a expiração registrada pela versão atual.
-- Uma referência já emitida, ainda que a atualização da parcela tenha falhado, exige conciliação.
SELECT D."DocEntry" AS "DocEntry", CASE WHEN D."U_TX_DocTypeRef" = 17 THEN D."U_TX_DocEntryRef" END AS "Pedido"
FROM "ODPI" D
WHERE D."DocStatus" = 'O'
  AND D."CANCELED" = 'N'
  AND IFNULL(D."U_venda_futura", 0) = 0
  AND (:docEntry = 0 OR D."DocEntry" = :docEntry)
  AND (
      (:semReferencia = 0 AND :docEntry > 0
          AND EXISTS (SELECT 1 FROM "DPI6" I WHERE I."DocEntry" = D."DocEntry"
                      AND IFNULL(I."U_pix_reference", '') <> ''))
      OR (:semReferencia = 1 AND D."U_TX_DocTypeRef" = 17 AND D."U_TX_DocEntryRef" > 0
          AND D."U_pix_expira_em" IS NOT NULL AND D."U_pix_expira_em" <> '' AND D."U_pix_expira_em" < :agora
          AND IFNULL(D."Comments", '') NOT LIKE '%[PIX-REF:%'
          AND NOT EXISTS (SELECT 1 FROM "ADOC" H WHERE H."DocEntry" = D."DocEntry" AND H."ObjType" = '203'
                          AND IFNULL(H."Comments", '') LIKE '%[PIX-REF:%')
          AND NOT EXISTS (SELECT 1 FROM "DPI6" I WHERE I."DocEntry" = D."DocEntry"
                          AND IFNULL(I."U_pix_reference", '') <> '')
          AND NOT EXISTS (SELECT 1 FROM "ADO6" A WHERE A."DocEntry" = D."DocEntry" AND A."ObjType" = '203'
                          AND IFNULL(A."U_pix_reference", '') <> ''))
  )
  AND D."PaidToDate" = 0
  AND IFNULL(D."DpmAppl", 0) = 0
  AND NOT EXISTS (SELECT 1 FROM "DPI6" I WHERE I."DocEntry" = D."DocEntry"
                  AND IFNULL(I."PaidToDate", 0) <> 0)
  AND NOT EXISTS (SELECT 1 FROM "RCT2" P WHERE P."DocEntry" = D."DocEntry" AND P."InvType" = 203)
  AND NOT EXISTS (SELECT 1 FROM "INV9" A WHERE A."BaseAbs" = D."DocEntry")
  AND NOT EXISTS (SELECT 1 FROM "RIN1" L INNER JOIN "ORIN" C ON C."DocEntry" = L."DocEntry"
                  WHERE L."BaseEntry" = D."DocEntry" AND L."BaseType" = 203 AND C."CANCELED" = 'N')
ORDER BY D."DocEntry"
LIMIT 20
