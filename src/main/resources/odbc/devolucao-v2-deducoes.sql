-- ICMS desonerado da nota por linha: o SAP o desconta do DocTotal, da nota e da devolucao, arredondado por linha.
-- RelateType 1 = sobre a mercadoria; os demais (frete da linha ou frete do cabecalho rateado) = sobre o frete.
SELECT T."LineNum", CASE WHEN T."RelateType" = 1 THEN 'MERCADORIA' ELSE 'FRETE' END AS "Parte",
       SUM(T."TaxSum") AS "Deducao", MAX(T."TaxRate") AS "Taxa"
FROM INV4 T
JOIN OSTT S ON S."AbsId" = T."staType"
WHERE T."DocEntry" = :nota AND UPPER(S."Name") LIKE '%DESONERADO%' AND T."TaxSum" <> 0
GROUP BY T."LineNum", CASE WHEN T."RelateType" = 1 THEN 'MERCADORIA' ELSE 'FRETE' END
