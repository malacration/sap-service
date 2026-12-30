-- Contratos de venda futura (alias {j}) que quem pede pode ver, com os filtros basicos da tela. Unico lugar da regra na lista: a
-- pagina, o total, as pernas soltas e o filtro de vendedor partem daqui (ContratosListaService preenche os parametros pelo login).
--   :todos = 1 so para admin; :vendedor = carteira do login (-2 = nenhuma); :filiais = filiais de leitura do login ((-2) = nenhuma);
--   os filtros so estreitam: :idContrato, :filial = -1, :cliente = '-1', :vendedorFiltro = -2 e 'todos' em :status (um ou mais) nao filtram.
-- INNER JOIN e linha obrigatoria como na lista antiga, do Service Layer: contrato sem eles nao aparece.
FROM "@AR_CONTRATO_FUTURO" {j}
INNER JOIN "OSLP" {j}_v ON {j}_v."SlpCode" = {j}."U_vendedor"
INNER JOIN "OBPL" {j}_f ON {j}_f."BPLId" = {j}."U_filial"
INNER JOIN "ORDR" {j}_p ON {j}_p."DocEntry" = {j}."U_orderDocEntry"
WHERE EXISTS (SELECT 1 FROM "@AR_CF_LINHA" {j}_l WHERE {j}_l."DocEntry" = {j}."DocEntry")
  AND (:todos = 1 OR {j}."U_vendedor" = :vendedor OR {j}."U_filial" IN (:filiais))
  AND (:idContrato = -1 OR {j}."DocEntry" = :idContrato)
  AND (:filial = -1 OR {j}."U_filial" = :filial)
  AND (:cliente = '-1' OR {j}."U_cardCode" = :cliente)
  AND (:vendedorFiltro = -2 OR {j}."U_vendedor" = :vendedorFiltro)
  AND ('todos' IN (:status) OR {j}."U_status" IN (:status))
