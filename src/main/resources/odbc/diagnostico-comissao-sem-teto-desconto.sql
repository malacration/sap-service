-- T10 do plano do desconto: comissoes com teto de desconto do vendedor vazio, zero ou fora de 0..100,
-- e quantas tabelas de preco (OPLN.U_tipoComissao) apontam para cada uma. Com teto vazio a regra
-- falha fechada (nenhum desconto permitido).
SELECT c."Code" AS "Comissao", c."Name" AS "Nome", c."U_desconto" AS "TetoDesconto",
       (SELECT COUNT(*) FROM "OPLN" t WHERE t."U_tipoComissao" = c."Code") AS "Tabelas"
FROM "@COMISSAO" c
WHERE c."U_desconto" IS NULL OR c."U_desconto" <= 0 OR c."U_desconto" > 100
ORDER BY 4 DESC, 1
