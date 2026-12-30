-- Decisoes registradas para os contratos excluidos da correcao (:codigos = CORRECAO-DECIDIDA-C<contrato>).
SELECT e."U_Contrato" AS "Contrato", e."U_Detalhe" AS "Motivo", e."U_Nome" AS "Nome",
    TO_VARCHAR(e."U_Data", 'YYYY-MM-DD') AS "Data", e."U_Hora" AS "Hora"
FROM "@AR_CF_EVENTO" e WHERE e."Code" IN (:codigos)
