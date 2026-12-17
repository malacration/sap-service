-- E-mail do ultimo usuario do SAP que atualizou o pedido (UserSign2); sem atualizacao, o de quem
-- criou (UserSign). Usada por AvisoTipoFreteContratoService.
SELECT
    usuario."USERID" AS "Usuario",
    usuario."E_Mail" AS "Email"
FROM ORDR pedido
INNER JOIN OUSR usuario ON usuario."USERID" = IFNULL(pedido."UserSign2", pedido."UserSign")
WHERE pedido."DocEntry" = :pedido
