-- Despesas do cabecalho da nota (frete = codigo 1). A devolucao do portal precisa manda-las: o SAP nao copia.
SELECT E."LineNum", E."ExpnsCode", E."LineTotal", E."U_frete_negociado"
FROM INV3 E
WHERE E."DocEntry" = :nota AND (E."LineTotal" <> 0 OR COALESCE(E."U_frete_negociado", 0) <> 0)
