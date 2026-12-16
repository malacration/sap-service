WITH "Candidatos" AS (
    SELECT D.*, C."U_orderDocEntry" AS "PedidoContrato"
    FROM "@AR_CONTRATO_FUTURO" C
    INNER JOIN "ODPI" D ON D."CardCode" = C."U_cardCode" AND D."BPLId" = C."U_filial"
    WHERE C."DocEntry" = :contrato
)
SELECT D."DocEntry", D."DocNum", D."DocDate", D."CardCode", D."BPLId", D."DocTotal",
       D."PaidToDate", D."CANCELED", D."DocStatus", D."CtlAccount", D."U_venda_futura", D."TransId",
       CASE WHEN J."TransId" IS NULL THEN 0 ELSE 1 END AS "LancamentoExiste",
       D."U_TX_DocTypeRef", D."U_TX_DocEntryRef", P."DocStatus" AS "PedidoStatus",
       P."CANCELED" AS "PedidoCancelado", D."PedidoContrato",
       COALESCE(PG."Pago", 0) AS "Pago", COALESCE(PG."PagamentosInvalidos", 0) AS "PagamentosInvalidos", COALESCE(A."Apropriado", 0) AS "Apropriado", COALESCE(A."ApropriacoesInvalidas", 0) AS "ApropriacoesInvalidas",
       COALESCE(I."Parcelas", 0) AS "Parcelas", COALESCE(I."NaoQuitadas", 0) AS "NaoQuitadas",
       COALESCE(I."PagoParcelas", 0) AS "PagoParcelas", COALESCE(I."ParcelasInvalidas", 0) AS "ParcelasInvalidas",
       COALESCE(RC."Conciliacoes", 0) AS "Conciliacoes", COALESCE(RC."OutrasConciliacoes", 0) AS "OutrasConciliacoes",
       CASE WHEN DV."BaseEntry" IS NULL THEN 0 ELSE 1 END AS "Devolvido"
FROM "Candidatos" D
LEFT JOIN "OJDT" J ON J."TransId" = D."TransId"
LEFT JOIN "ORDR" P ON D."U_TX_DocTypeRef" = 17 AND P."DocEntry" = D."U_TX_DocEntryRef"
LEFT JOIN (
    SELECT L."DocEntry", SUM(L."SumApplied") AS "Pago",
           SUM(CASE WHEN L."SumApplied" IS NULL THEN 1 ELSE 0 END) AS "PagamentosInvalidos"
    FROM "RCT2" L INNER JOIN "Candidatos" D0 ON D0."DocEntry" = L."DocEntry"
    INNER JOIN "ORCT" R ON R."DocEntry" = L."DocNum" AND R."Canceled" = 'N'
    WHERE L."InvType" = '203' GROUP BY L."DocEntry"
) PG ON PG."DocEntry" = D."DocEntry"
LEFT JOIN (
    SELECT L."BaseAbs", SUM(L."DrawnSum") AS "Apropriado",
           SUM(CASE WHEN L."DrawnSum" IS NULL THEN 1 ELSE 0 END) AS "ApropriacoesInvalidas"
    FROM "INV9" L INNER JOIN "Candidatos" D0 ON D0."DocEntry" = L."BaseAbs"
    INNER JOIN "OINV" N ON N."DocEntry" = L."DocEntry" AND N."CANCELED" = 'N'
    GROUP BY L."BaseAbs"
) A ON A."BaseAbs" = D."DocEntry"
LEFT JOIN (
    SELECT I0."DocEntry", COUNT(*) AS "Parcelas",
           SUM(CASE WHEN COALESCE(I0."InsTotal", 0) - COALESCE(I0."PaidToDate", 0) > 0.01 THEN 1 ELSE 0 END) AS "NaoQuitadas",
           SUM(COALESCE(I0."PaidToDate", 0)) AS "PagoParcelas",
           SUM(CASE WHEN I0."InsTotal" IS NULL OR I0."PaidToDate" IS NULL THEN 1 ELSE 0 END) AS "ParcelasInvalidas"
    FROM "DPI6" I0 INNER JOIN "Candidatos" D0 ON D0."DocEntry" = I0."DocEntry" GROUP BY I0."DocEntry"
) I ON I."DocEntry" = D."DocEntry"
LEFT JOIN (
    SELECT ME."SrcObjAbs", COUNT(*) AS "Conciliacoes",
           SUM(CASE WHEN COALESCE(OT."SrcObjTyp", '') <> '24' THEN 1 ELSE 0 END) AS "OutrasConciliacoes"
    FROM "ITR1" ME INNER JOIN "Candidatos" D0 ON D0."DocEntry" = ME."SrcObjAbs"
    INNER JOIN "OITR" R ON R."ReconNum" = ME."ReconNum" AND R."Canceled" = 'N'
    INNER JOIN "ITR1" OT ON OT."ReconNum" = ME."ReconNum"
        AND NOT (OT."SrcObjTyp" = ME."SrcObjTyp" AND OT."SrcObjAbs" = ME."SrcObjAbs")
    WHERE ME."SrcObjTyp" = '203' GROUP BY ME."SrcObjAbs"
) RC ON RC."SrcObjAbs" = D."DocEntry"
LEFT JOIN (
    SELECT DISTINCT L."BaseEntry" FROM "RIN1" L INNER JOIN "Candidatos" D0 ON D0."DocEntry" = L."BaseEntry"
    INNER JOIN "ORIN" N ON N."DocEntry" = L."DocEntry" AND N."CANCELED" = 'N'
    WHERE L."BaseType" = 203
) DV ON DV."BaseEntry" = D."DocEntry"
ORDER BY D."DocDate" DESC, D."DocEntry" DESC
