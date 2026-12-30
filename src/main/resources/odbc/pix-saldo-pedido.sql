-- Pedido sem nada faturado, nem mercadoria nem frete: o DocTotal do SAP, exato. Com parte fechada ou faturada: o total sem as despesas (inclusive o
-- desconto de cabeçalho) repartido pelo peso monetário das linhas, mais o frete que o SAP ainda tem em aberto. O frete é
-- faturado à parte das mercadorias, então não entra na proporção.
-- Contrato e EntregaVF marcam a entrega de venda futura: ela é paga pelo adiantamento do contrato, que não está ligado ao pedido.
WITH LINHAS AS (
    SELECT SUM(IFNULL(L."GTotal", 0)) AS "Total",
           SUM(CASE WHEN L."LineStatus" = 'O' THEN IFNULL(L."GTotal", 0) *
               CASE WHEN L."Quantity" > 0 THEN LEAST(GREATEST(L."OpenQty", 0) / L."Quantity", 1) ELSE 1 END
               ELSE 0 END) AS "EmAberto",
           SUM(CASE WHEN L."LineStatus" = 'O' THEN 1 ELSE 0 END) AS "Abertas",
           SUM(CASE WHEN L."LineStatus" = 'O' AND IFNULL(L."OpenQty", 0) >= IFNULL(L."Quantity", 0)
                    THEN 1 ELSE 0 END) AS "Inteiras",
           COUNT(*) AS "Quantidade"
    FROM "RDR1" L
    WHERE L."DocEntry" = :pedido
), FRETE AS (
    SELECT SUM(GREATEST(IFNULL(E."LineTotal", 0) - IFNULL(E."PaidToDate", 0), 0)) AS "EmAberto"
    FROM "RDR3" E
    WHERE E."DocEntry" = :pedido AND E."Status" = 'O'
), ADIANTAMENTOS AS (
    SELECT SUM(GREATEST(IFNULL(D."PaidToDate", 0) - IFNULL(D."DpmAppl", 0), 0)) AS "Pago",
           SUM(GREATEST(CASE WHEN D."DocStatus" = 'O' THEN D."DocTotal"
                               ELSE IFNULL(D."PaidToDate", 0) END - IFNULL(D."DpmAppl", 0), 0)) AS "Comprometido"
    FROM "ODPI" D
    WHERE D."U_TX_DocEntryRef" = :pedido AND D."U_TX_DocTypeRef" = 17
      AND D."CANCELED" = 'N'
      AND NOT EXISTS (
          SELECT 1 FROM "RIN1" L INNER JOIN "ORIN" R ON R."DocEntry" = L."DocEntry"
          WHERE L."BaseType" = 203 AND L."BaseEntry" = D."DocEntry" AND R."CANCELED" = 'N'
      )
)
SELECT P."DocTotal" AS "ValorTotal", P."CardCode", P."BPLId",
       IFNULL(P."U_venda_futura", 0) AS "Contrato", IFNULL(P."U_entrega_vf", 0) AS "EntregaVF",
       CASE WHEN P."DocStatus" <> 'O' OR P."CANCELED" <> 'N' OR IFNULL(L."Abertas", 0) = 0 THEN 0
            WHEN L."Inteiras" = L."Quantidade" AND IFNULL(F."EmAberto", 0) = IFNULL(P."TotalExpns", 0) THEN P."DocTotal"
            WHEN L."Total" > 0 THEN FLOOR(((P."DocTotal" - IFNULL(P."TotalExpns", 0)) *
                LEAST(1, GREATEST(0, L."EmAberto" / NULLIF(L."Total", 0))) + IFNULL(F."EmAberto", 0)) * 100) / 100
            ELSE 0 END AS "ValorEmAberto",
       IFNULL(A."Pago", 0) AS "ValorPago",
       IFNULL(A."Comprometido", 0) AS "ValorComprometido"
FROM "ORDR" P CROSS JOIN LINHAS L CROSS JOIN FRETE F CROSS JOIN ADIANTAMENTOS A
WHERE P."DocEntry" = :pedido
