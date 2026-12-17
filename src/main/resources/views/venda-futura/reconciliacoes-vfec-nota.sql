SELECT DISTINCT h."ReconNum"
FROM "OITR" h
JOIN "ITR1" n ON n."ReconNum" = h."ReconNum"
JOIN "ITR1" l ON l."ReconNum" = h."ReconNum" AND l."SrcObjTyp" = 30
JOIN "OJDT" j ON j."TransId" = l."TransId" AND j."TransCode" = 'VFEC'
JOIN "OINV" i ON i."DocEntry" = n."SrcObjAbs" AND TO_NVARCHAR(i."DocNum") = j."Ref1"
WHERE h."Canceled" = 'N' AND h."ReconType" = 0
  AND n."SrcObjTyp" = 13 AND n."SrcObjAbs" = :docEntry
  AND i."U_entrega_vf" = '1' AND i."U_venda_futura" > 0
  AND EXISTS (SELECT 1 FROM "JDT1" p WHERE p."TransId" = j."TransId"
      AND p."ShortName" = i."CardCode" AND p."BPLId" = i."BPLId")
  AND COALESCE(j."StornoToTr", 0) = 0
  AND NOT EXISTS (SELECT 1 FROM "OJDT" e WHERE e."StornoToTr" = j."TransId")
