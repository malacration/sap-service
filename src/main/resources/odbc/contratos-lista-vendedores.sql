-- Vendedores do filtro da lista: so os que tem contrato que quem pede pode ver.
SELECT DISTINCT c_v."SlpCode" AS "Codigo", c_v."SlpName" AS "Nome"
{{contratos-visiveis:c}}
ORDER BY c_v."SlpName", c_v."SlpCode"
