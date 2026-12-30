-- Dados fiscais da nota de entrega, por linha. CfopIn = CFOP que o SAP grava na devolucao dessa linha.
SELECT O."BPLId", O."Model", O."DocDate", O."AtcEntry",
       I."LineNum", I."Quantity", I."Usage", I."TaxCode", I."CFOPCode", I."U_preco_negociado", I."U_preco_base",
       T."CfopIn"
FROM OINV O
JOIN INV1 I ON I."DocEntry" = O."DocEntry"
LEFT JOIN OSTC T ON T."Code" = I."TaxCode"
WHERE O."DocEntry" = :nota
ORDER BY I."LineNum"
