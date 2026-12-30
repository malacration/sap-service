-- O que falta pagar de cada parcela da nota. O Service Layer nao manda o valor pago por parcela.
SELECT I."InstlmntID" AS "Parcela", I."InsTotal" - IFNULL(I."PaidToDate", 0) AS "Saldo"
FROM "INV6" I
WHERE I."DocEntry" = :nota
