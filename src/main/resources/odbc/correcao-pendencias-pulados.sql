-- Documentos que as rotinas automaticas pulam hoje em cada contrato (:contratos), com os mesmos filtros delas:
-- entrega com VFET ainda sem apropriacao (ConciliacaoVendaFuturaSchedule; o memo e o de memoReclassificacaoEntrega) e
-- devolucao na fila do estorno (ReclassificacaoEntregaVendaFuturaSchedule.estorno), menos a cancelada e a de adiantamento
-- feita pelo portal, que nao tem nada a estornar.
SELECT p."Contrato", COUNT(*) AS "Documentos"
FROM (
    SELECT n."U_venda_futura" AS "Contrato", n."DocEntry"
    FROM OINV n
    WHERE n."U_venda_futura" IN (:contratos) AND n."U_entrega_vf" = '1' AND n."CANCELED" = 'N'
      AND EXISTS (
          SELECT 1 FROM OJDT j
          WHERE j."TransCode" IN ('VFET', 'VFEC') AND {{codigo-reclassificacao:j}} = 'VFET' AND j."Ref1" = TO_NVARCHAR(n."DocNum") AND j."TaxDate" > '2024-12-04'
            AND j."Memo" = 'Reclassificação entrega. Mercadoria venda futura [' || n."U_venda_futura" || ']. NF Num ' || n."DocNum"
            AND j."StornoToTr" IS NULL
            AND NOT EXISTS (SELECT 1 FROM OJDT e WHERE e."StornoToTr" = j."TransId")
      )
    UNION ALL
    SELECT d."U_venda_futura", d."DocEntry"
    FROM ORIN d
    WHERE d."U_venda_futura" IN (:contratos) AND d."U_conciliar_automatico" = '1' AND d."DocDate" > '2024-11-05'
      AND d."CANCELED" = 'N'
      AND NOT (IFNULL(d."U_operacao_portal", '') <> '' AND EXISTS (
          SELECT 1 FROM RIN1 l WHERE l."DocEntry" = d."DocEntry" AND l."BaseType" = 203))
) p
GROUP BY p."Contrato"
