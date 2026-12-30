-- Situacao atual dos contratos da lista fixa de correcoes.
SELECT c."DocEntry" AS "Contrato", c."U_status" AS "Status" FROM "@AR_CONTRATO_FUTURO" c WHERE c."DocEntry" IN (:contratos)
