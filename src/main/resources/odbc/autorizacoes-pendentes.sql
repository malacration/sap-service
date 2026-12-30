-- Autorizacoes ainda nao decididas, com o documento retido (ReservasRetiradaVendaFutura). O contrato so existe dentro do
-- documento, em JSON, e um ilegivel tambem precisa chegar la: por isso o filtro e so pela situacao.
SELECT "Code", "U_payload" AS "Payload"
FROM "@AUTORIZACAO"
WHERE "U_status" = 'PENDENTE'
