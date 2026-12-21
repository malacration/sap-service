SELECT
	"@AR_CONTRATO_FUTURO"."DocEntry",
	"@AR_CONTRATO_FUTURO"."U_orderDocEntry",
	"@AR_CONTRATO_FUTURO"."U_cardCode",
	"@AR_CONTRATO_FUTURO"."U_vendedor",
	"@AR_CONTRATO_FUTURO"."U_cardName",
	"@AR_CONTRATO_FUTURO"."U_filial",
	"@AR_CONTRATO_FUTURO"."U_valorFrete",
	"@AR_CONTRATO_FUTURO"."U_Localidade",
	"@AR_CONTRATO_FUTURO"."U_RegiaoCode",
	"@AR_CONTRATO_FUTURO"."U_condicaoPagamento",
	"OCTG"."PymntGroup" as "CondicaoPagamentoNome",
	"@AR_CONTRATO_FUTURO"."U_status",
	"@AR_CONTRATO_FUTURO"."DocNum",
	"@AR_CONTRATO_FUTURO"."Series",
	"@AR_CONTRATO_FUTURO"."U_dataCriacao",
	"OSLP"."SlpName" as "SalesEmployeeName",
	"ORDR"."DocNum" as "OrderDocNum",
	"OBPL"."BPLName" as "Bplname",
    "@AR_CONTRATO_FUTURO"."U_valorProdutos"
FROM
	"@AR_CONTRATO_FUTURO"
	INNER JOIN "@AR_CF_LINHA" ON ("@AR_CF_LINHA"."DocEntry" = "@AR_CONTRATO_FUTURO"."DocEntry")
	INNER JOIN "OSLP" ON ("@AR_CONTRATO_FUTURO"."U_vendedor" = "OSLP"."SlpCode")
	INNER JOIN "OBPL" ON ("@AR_CONTRATO_FUTURO"."U_filial" = "OBPL"."BPLId")
	INNER JOIN "ORDR" ON ("ORDR"."DocEntry" = "@AR_CONTRATO_FUTURO"."U_orderDocEntry" )
	LEFT JOIN "OCTG" ON ("OCTG"."GroupNum" = "@AR_CONTRATO_FUTURO"."U_condicaoPagamento")
where
    ("@AR_CONTRATO_FUTURO"."U_vendedor" = :vendedor or "@AR_CONTRATO_FUTURO"."U_vendedor" < :superVendedor)
    AND ("@AR_CONTRATO_FUTURO"."DocEntry" = :idContrato or "@AR_CONTRATO_FUTURO"."DocEntry" < :idContratoIsFilter)
    AND ("@AR_CONTRATO_FUTURO"."U_filial" = :filial or "@AR_CONTRATO_FUTURO"."U_filial" < :filialIsFilter)
    AND ("@AR_CONTRATO_FUTURO"."U_cardCode" = :cliente OR "@AR_CONTRATO_FUTURO"."U_cardCode" < :clienteIsFilter)
    AND ("@AR_CONTRATO_FUTURO"."U_status" = :status OR "@AR_CONTRATO_FUTURO"."U_status" < :statusIsFilter)
group by
	"@AR_CONTRATO_FUTURO"."DocEntry",
	"@AR_CONTRATO_FUTURO"."U_orderDocEntry",
	"@AR_CONTRATO_FUTURO"."U_cardCode",
	"@AR_CONTRATO_FUTURO"."U_vendedor",
	"@AR_CONTRATO_FUTURO"."U_cardName",
	"@AR_CONTRATO_FUTURO"."U_filial",
	"@AR_CONTRATO_FUTURO"."U_valorFrete",
	"@AR_CONTRATO_FUTURO"."U_Localidade",
	"@AR_CONTRATO_FUTURO"."U_RegiaoCode",
	"@AR_CONTRATO_FUTURO"."U_condicaoPagamento",
	"OCTG"."PymntGroup",
	"@AR_CONTRATO_FUTURO"."U_status",
	"@AR_CONTRATO_FUTURO"."DocNum",
	"@AR_CONTRATO_FUTURO"."Series",
	"@AR_CONTRATO_FUTURO"."U_dataCriacao",
	"OSLP"."SlpName",
	"ORDR"."DocNum",
	"OBPL"."BPLName",
    "@AR_CONTRATO_FUTURO"."U_valorProdutos"
ORDER BY "@AR_CONTRATO_FUTURO"."U_dataCriacao" DESC, "@AR_CONTRATO_FUTURO"."DocEntry" DESC