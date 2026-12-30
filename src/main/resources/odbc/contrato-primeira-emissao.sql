-- Dia da primeira emissao de adiantamento do contrato pelo portal, achada pelo texto que ela grava em "Comments".
-- Nao filtra por "U_venda_futura": a troca, a devolucao e a equalizacao limpam esse campo no titulo que devolvem.
-- Vem nulo quando os primeiros titulos nasceram de uma equalizacao: ela contou o prazo da criacao do contrato, e a proxima conta igual.
SELECT CASE WHEN MIN(D."DocDate") = MIN(CASE WHEN IFNULL(D."U_operacao_portal", '') NOT LIKE 'equalizar%' THEN D."DocDate" END)
            THEN MIN(D."DocDate") END AS "Data"
FROM "ODPI" D
WHERE D."CardCode" = :cliente AND D."Comments" = :texto
