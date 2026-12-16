package br.andrew.sap.infrastructure.create.udo

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.entity.*
import br.andrew.sap.model.enums.YesNo
import br.andrew.sap.model.sap.sistema.TableMd
import br.andrew.sap.model.sap.sistema.TbType
import br.andrew.sap.services.structs.UserFieldsMDService
import br.andrew.sap.services.structs.UserKeyMDService
import br.andrew.sap.services.structs.UserObjectsMDService
import br.andrew.sap.services.structs.UserTablesMDService
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile

@Configuration
@Profile("!test")
@ConditionalOnProperty(value = ["fields.vf"], havingValue = "true", matchIfMissing = false)
class ContratoVendaFuturaConfiguration(val userFieldsMDService: UserFieldsMDService,
                                       val udoService: UserObjectsMDService,
                                       val userKeyService: UserKeyMDService,
                                       val  tableService: UserTablesMDService
) {

    init {
        listOf(
            TableMd(
                "AR_CONTRATO_FUTURO","Contratos venda futura", TbType.bott_Document
            ),
            TableMd(
                "AR_CF_LINHA","Contrato Linha ", TbType.bott_DocumentLines
            ),
        ).forEach{ tableService.findOrCreate(it)}

        listOf(
            FieldMd("orderDocEntry","Pedido","@AR_CONTRATO_FUTURO", null).also {
                it.LinkedSystemObject = LinkedSystemObject.ulOrders
            },
            FieldMd("cardCode","Cliente","@AR_CONTRATO_FUTURO", DbType.db_Alpha).also {
                it.LinkedSystemObject = LinkedSystemObject.ulBusinessPartners
            },
            FieldMd("cardName","Nome Cliente","@AR_CONTRATO_FUTURO", DbType.db_Alpha),
            FieldMd("dataCriacao","Data de Criação","@AR_CONTRATO_FUTURO", DbType.db_Date),
            FieldMd("valorFrete","Valor Frete","@AR_CONTRATO_FUTURO", DbType.db_Float),

            //Localidade de entrega negociada. E a UNICA entrada de calculo de frete que o
            //contrato guarda: a regiao e as faixas sao sempre relidas do cadastro vigente da
            //filial, entao editar a tabela de frete nao muda contrato nenhum sozinho - so um
            //recalculo explicito (troca) muda.
            FieldMd("Localidade","Localidade de Entrega","@AR_CONTRATO_FUTURO", DbType.db_Numeric),

            //Regiao que valia na assinatura. Historico, para responder "com que regiao este
            //contrato foi fechado" - NUNCA entra em calculo. Distancia nao e guardada de
            //proposito: e atributo da regiao, muda com o cadastro, e um numero desatualizado
            //aqui so convidaria alguem a usa-lo.
            FieldMd("RegiaoCode","Regiao na Assinatura","@AR_CONTRATO_FUTURO", DbType.db_Alpha),

            FieldMd("valorProdutos","Valor Produtos","@AR_CONTRATO_FUTURO", DbType.db_Float),

            //Condicao de pagamento (OCTG.GroupNum) do pedido original - define o desconto
            //financeiro dos produtos novos na troca. Contrato antigo nasce sem e e preenchido
            //sob demanda (CondicaoPagamentoContratoService.sanitiza).
            FieldMd("condicaoPagamento","Condição de Pagamento","@AR_CONTRATO_FUTURO", DbType.db_Numeric),

            FieldMd("filial","Filial","@AR_CONTRATO_FUTURO", DbType.db_Numeric),
            FieldMd("observacao","observacao","@AR_CONTRATO_FUTURO", DbType.db_Memo),
            FieldMd("vendedor","Vendedor","@AR_CONTRATO_FUTURO", DbType.db_Float).also {
                //TODO um dia ver se existe vendedor nesse vinculo
                it.LinkedSystemObject = LinkedSystemObject.ulInventoryGenExit
            },
            FieldMd("status","status","@AR_CONTRATO_FUTURO", DbType.db_Alpha).also {
                it.defaultValue = "aberto"
            },
            //Entrega ou retirada, a partir do Incoterms do pedido de origem (TipoFrete). Vazio em
            //contrato antigo: a troca resolve pelo pedido. INDEFINIDO bloqueia a troca.
            FieldMd("tipoFrete","Tipo de Frete","@AR_CONTRATO_FUTURO", DbType.db_Alpha).also {
                it.size = 15
                it.ValidValuesMD = listOf(ValuesMd("ENTREGA","Entrega"), ValuesMd("RETIRADA","Retirada"),
                    ValuesMd("INDEFINIDO","Indefinido"))
            },
        ).forEach {
            userFieldsMDService.findOrCreate(it)
        }

        listOf(
            FieldMd("itemCode","Produto","@AR_CF_LINHA").also {
                it.LinkedSystemObject = LinkedSystemObject.ulItems
            },
            FieldMd("description","Descrição","@AR_CF_LINHA", DbType.db_Alpha),
            FieldMd("precoNegociado","Valor Negociado","@AR_CF_LINHA", DbType.db_Float),
            FieldMd("quantity","Quantidade","@AR_CF_LINHA", DbType.db_Float),
            FieldMd("precoBase","Preço base","@AR_CF_LINHA", DbType.db_Float),
            FieldMd("desconto","desconto vendedor","@AR_CF_LINHA", DbType.db_Float),
            FieldMd("comissao","comissão","@AR_CF_LINHA", DbType.db_Float),
            FieldMd("MeasureUnit","Unidade Medida","@AR_CF_LINHA", DbType.db_Alpha),
            //tabela de preco da linha: sem ela nao da para saber depois qual comissao/teto valia
            FieldMd("idTabela","Tabela de preco","@AR_CF_LINHA", DbType.db_Numeric),
        ).forEach {
            userFieldsMDService.findOrCreate(it)
        }

        val udoProperties = getUserDefined()
        udoService.findOrCreate(udoProperties)

        listOf(
            UserKeyMD("ukOrder","@AR_CONTRATO_FUTURO",YesNo.tYES,listOf(Elements("orderDocEntry"))),
        ).forEach { userKeyService.findOrCreate(it) }


        listOf(
            FieldMd("venda_futura","Contrato Venda Futura","OINV", DbType.db_Alpha)
                .also { it.linkedUDO = udoProperties.Code },
            //Vencimento do boleto que a troca substituiu, quando ele ja estava vencido e a troca foi
            //liberada com novo vencimento. A checagem de inadimplencia do contrato usa esta data
            //(cliente-em-atraso-venda-futura-v2.sql): renegociar na troca nao apaga o atraso.
            FieldMd("vencimento_original","Vencimento original (troca VF)","OINV", DbType.db_Date),
        ).forEach { userFieldsMDService.findOrCreate(it) }

        val updatePedido = FieldMd("conciliar_automatico","Conciliar automaticamente?","OINV")
            .also {
                it.ValidValuesMD = listOf(ValuesMd("0","NÃO"), ValuesMd("1","SIM"))
                it.defaultValue = "1"
        }
        userFieldsMDService.findOrCreate(updatePedido)

    }

    fun delete(ud : UserDefinedObject) : OData? {
        val predicates = mutableListOf(
            Predicate("Code",ud.Code, Condicao.EQUAL),
        )
        val result = udoService.get(Filter(predicates))
        if(!result.tryGetValues<UserDefinedObject>().isEmpty()){
            println("Excluindo code objet")
            return udoService.delete("'${ud.Code}'")
        }
        return null
    }

    private fun getUserDefined(): UserDefinedObject {
        val ud = UserDefinedObject("AR_CONTRATO_FUTURO", "Contrato Venda Futura",
            "AR_CONTRATO_FUTURO",
            UDOObjType.boud_Document,
            YesNo.tNO)
        ud.popChildTable(ChildTables("AR_CF_LINHA"))
        ud.UserObjectMD_FormColumns.addAll(listOf(
            FormColumns("DocEntry","DocEntry",0),
            FormColumns("DocNum","DocNum",0)
        ))

//        ud.UserObjectMD_FindColumns.addAll(listOf(
//            FindColumns("CreateDate","CreateDate"),
//            FindColumns("UpdateDate","UpdateDate"),
//            FindColumns("U_orderDocEntry","Pedido"),
//            FindColumns("U_cardCode","Cliente"),
//            FindColumns("U_dataCriacao","Data de Criação"),
//            FindColumns("U_valorFrete","Valor Frete"),
//        ))

        JacksonMappers.kotlin().writeValueAsString(ud)
        return ud;
    }
}

