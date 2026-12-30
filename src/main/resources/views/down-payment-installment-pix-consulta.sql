SELECT
    inst."DocEntry" AS "DocEntry",
    inst."InstlmntID" AS "InstallmentId",
    dpi."U_venda_futura" AS "Contrato",
    dpi."U_TX_DocEntryRef" AS "PixDocEntryBase",
    dpi."U_TX_DocTypeRef" AS "PixDocTypeBase"
FROM
    DPI6 inst
    LEFT JOIN ODPI dpi on(dpi."DocEntry" = inst."DocEntry")
WHERE
    inst."U_pix_reference" is not null
    and dpi."CANCELED" = 'N'
    and dpi."DocStatus" = 'O'
    and inst."Status" <> 'C'
    and (inst."U_pix_consultar_ate" is null or inst."U_pix_consultar_ate" >= :now)
    and (inst."U_pix_proxima_consulta_em" is null or inst."U_pix_proxima_consulta_em" <= :now)
