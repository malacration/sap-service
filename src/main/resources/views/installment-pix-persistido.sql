SELECT
    inst."InstlmntID" AS "InstallmentId",
    inst."U_QrCodePix",
    inst."U_pix_reference",
    inst."U_pix_textContent",
    inst."U_pix_link",
    inst."U_pix_due_date",
    inst."U_pix_consulta_final",
    inst."U_pix_proxima_consulta_em"
FROM
    INV6 inst
WHERE
    inst."DocEntry" = :docEntry
