SELECT
    "T0"."DocEntry",
    "T0"."DocNum",
    "T0"."CardCode",
    "T0"."CardName",
    "T0"."DocDate",
    "T1"."LineNum" AS "BaseLine",
    "T1"."ItemCode",
    "T1"."Dscription",
    "T1"."Quantity",
    "T1"."UomCode",
    b."DflWhs",
    "T1"."U_ORD_CARREGAMENTO",
    "T0"."Address2",
    "T0"."Comments",
    "T1"."Weight1",
    d."Name",
    e."SlpName",
   "T1"."DistribSum",
    e."Telephone",
    e."Mobil",
    k."Cellular" AS "ClienteCelular",
    k."Phone1" AS "ClienteTelefone",
    "T1"."Usage"
FROM RDR1 "T1"
    JOIN ORDR "T0" ON "T0"."DocEntry" = "T1"."DocEntry"
    JOIN "OBPL" b ON "T0"."BPLId" = b."BPLId"
    LEFT JOIN "CRD1" c ON c."CardCode" = "T0"."CardCode" AND c."Address" = 'ENTREGA'
    LEFT JOIN "@RO_LOCAIS" d ON d."Code" = c."U_Localidade"
    LEFT JOIN "OSLP" e ON e."SlpCode" = "T0"."SlpCode"
    LEFT JOIN "OCRD" k ON k."CardCode" = "T0"."CardCode"
    WHERE "T1"."U_ORD_CARREGAMENTO" = :U_ORD_CARREGAMENTO
    AND "T0"."CANCELED" = 'N'
    AND NOT ("T1"."LineStatus" = 'C' AND IFNULL("T1"."TargetType", -1) = -1 AND IFNULL("T1"."TrgetEntry", -1) = -1)
