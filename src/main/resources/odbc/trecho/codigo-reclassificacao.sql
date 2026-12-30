-- Codigo que vale para a reclassificacao de uma entrega (linha {j} da OJDT, rotulo VFET ou VFEC). Entra nas outras
-- consultas por {{codigo-reclassificacao:alias}} (SqlResource).
--
-- O SAP recusa trocar o TransCode de um lancamento de mes bloqueado (OFPR."PeriodStat" = 'Y'; status C aceita), e o rotulo
-- fica como estava. Por isso o codigo sai da contabilidade:
--   conciliada com a apropriacao ativa da propria nota = VFEC, mesmo com rotulo VFET;
--   rotulo VFEC em mes bloqueado, sem essa conciliacao = VFET (apropriacao desfeita por uma devolucao);
--   nos outros casos vale o rotulo: VFEC sem apropriacao em mes aberto continua sendo erro a conferir.
CASE
    WHEN EXISTS (
        SELECT 1 FROM "ITR1" cr_v
        JOIN "OITR" cr_c ON cr_c."ReconNum" = cr_v."ReconNum" AND cr_c."Canceled" = 'N'
        JOIN "ITR1" cr_p ON cr_p."ReconNum" = cr_v."ReconNum"
        JOIN "OINV" cr_a ON cr_a."TransId" = cr_p."TransId" AND cr_a."CANCELED" = 'N'
        JOIN "OINV" cr_n ON cr_n."DocEntry" = cr_a."U_TX_DocEntryRef" AND TO_NVARCHAR(cr_n."DocNum") = {j}."Ref1"
        WHERE cr_v."TransId" = {j}."TransId"
    ) THEN 'VFEC'
    WHEN {j}."TransCode" = 'VFEC' AND EXISTS (
        SELECT 1 FROM "OFPR" cr_f WHERE cr_f."AbsEntry" = {j}."FinncPriod" AND cr_f."PeriodStat" = 'Y'
    ) THEN 'VFET'
    ELSE {j}."TransCode"
END
