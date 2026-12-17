-- Ultima PESSOA que gravou o pedido no SAP, com o e-mail do cadastro (OUSR). Usada por
-- AvisoTipoFreteContratoService.
--
-- O portal e os schedules gravam o pedido com o usuario do Service Layer (sap.service.layer.user),
-- que encobre no UserSign2 quem mexeu antes. Por isso entra tambem o
-- historico (ADOC, ObjType 17) e vale a versao mais nova de outro usuario: a atual (ORDR) primeiro,
-- depois o historico pelo LogInstanc. Versao sem atualizacao (UserSign2 nulo) conta por quem criou.
-- Nenhuma linha = pedido que so passou pelo portal.
--
-- :usuariosTecnicos = contas que nao sao pessoa (integracao, manager...), ja em maiusculas. O
-- AvisoTipoFreteContratoService troca o marcador por um bind por usuario (:usuarioTecnico0, ...):
-- o valor nunca entra no texto da query.
SELECT
    usuario."USER_CODE" AS "Usuario",
    usuario."E_Mail" AS "Email"
FROM (
    SELECT
        1 AS "Atual",
        0 AS "Versao",
        IFNULL(pedido."UserSign2", pedido."UserSign") AS "IdUsuario"
    FROM ORDR pedido
    WHERE pedido."DocEntry" = :pedido
    UNION ALL
    SELECT
        0 AS "Atual",
        historico."LogInstanc" AS "Versao",
        IFNULL(historico."UserSign2", historico."UserSign") AS "IdUsuario"
    FROM ADOC historico
    WHERE historico."ObjType" = '17'
        AND historico."DocEntry" = :pedido
) versao
INNER JOIN OUSR usuario ON usuario."USERID" = versao."IdUsuario"
WHERE UPPER(usuario."USER_CODE") NOT IN (:usuariosTecnicos)
ORDER BY versao."Atual" DESC, versao."Versao" DESC
LIMIT 1
