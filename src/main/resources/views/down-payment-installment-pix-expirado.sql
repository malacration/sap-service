SELECT
    inst."DocEntry" AS "DocEntry",
    inst."InstlmntID" AS "InstallmentId",
    dpi."DocDate",
    dpi."DocNum",
    dpi."U_TX_DocEntryRef" AS "PixDocEntryBase",
    dpi."U_TX_DocTypeRef" AS "PixDocTypeBase"
FROM
    DPI6 inst
        LEFT JOIN ODPI dpi on(dpi."DocEntry" = inst."DocEntry")
WHERE
    inst."U_pix_reference" IS NOT NULL
    AND (inst."U_pix_consultar_ate" < :now
         OR (inst."U_pix_consultar_ate" IS NULL
             AND dpi."U_TX_DocEntryRef" IS NOT NULL AND dpi."U_TX_DocTypeRef" IS NOT NULL))
    AND dpi."DocStatus" = 'O'
    AND dpi."CANCELED" = 'N'
    AND dpi."U_venda_futura" IS NULL
