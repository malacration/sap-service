-- Adiantamentos (ODPI) gravados por uma operacao do portal: U_operacao_portal = '<operacao>|<parcela>'.
-- Todos, inclusive cancelado ou ja fora do contrato: quem chama decide se a operacao ainda pode ser retomada.
SELECT
    adiantamento."DocEntry" AS "DocEntry",
    adiantamento."U_operacao_portal" AS "Operacao"
FROM ODPI adiantamento
WHERE adiantamento."U_operacao_portal" LIKE :operacao || '|%'
