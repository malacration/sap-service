-- Adiantamentos abertos dos pedidos com PIX emitido: antes de faturar, o banco diz se algum já foi pago.
SELECT DISTINCT D."U_TX_DocEntryRef" AS "Pedido", D."DocEntry" AS "Adiantamento"
FROM "ODPI" D
INNER JOIN "DPI6" I ON I."DocEntry" = D."DocEntry"
WHERE D."U_TX_DocTypeRef" = 17 AND D."U_TX_DocEntryRef" IN (:pedidos)
  AND D."DocStatus" = 'O' AND D."CANCELED" = 'N'
  AND I."Status" = 'O' AND IFNULL(I."U_pix_reference", '') <> ''
ORDER BY 1, 2
