-- Notas do contrato (:contrato) conciliadas com uma devolucao dele que nao tem documento base: a mercadoria voltou, mas a
-- devolucao nao diz de qual nota. Mesma condicao de saldo-itens-contrato.sql, contratos-com-saldo.sql e
-- contratos-status-revisao.sql; usada por StatusContratoVendaFuturaService.entregas (Contrato.entregueLiquido).
SELECT n."DocEntry" AS "Nota"
FROM "OINV" n
WHERE n."U_venda_futura" = :contrato AND n."CANCELED" = 'N' AND EXISTS (
        SELECT 1 FROM "ITR1" a
        INNER JOIN "OITR" o ON o."ReconNum" = a."ReconNum" AND o."Canceled" = 'N'
        INNER JOIN "ITR1" k ON k."ReconNum" = a."ReconNum"
        INNER JOIN "ORIN" d ON d."TransId" = k."TransId"
        WHERE a."TransId" = n."TransId" AND d."CANCELED" = 'N' AND d."U_venda_futura" = n."U_venda_futura"
          AND NOT EXISTS (SELECT 1 FROM "RIN1" b WHERE b."DocEntry" = d."DocEntry" AND b."BaseType" IN (13, 203))
    )
