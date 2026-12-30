-- O que falta pagar de cada parcela do adiantamento. O Service Layer nao manda o valor pago por parcela.
SELECT I."InstlmntID" AS "Parcela", I."InsTotal" - IFNULL(I."PaidToDate", 0) AS "Saldo"
FROM "DPI6" I
WHERE I."DocEntry" = :adiantamento
