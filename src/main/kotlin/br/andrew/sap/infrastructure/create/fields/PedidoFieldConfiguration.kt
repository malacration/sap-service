package br.andrew.sap.infrastructure.create.fields

import br.andrew.sap.model.entity.DbType
import br.andrew.sap.model.entity.FieldMd
import br.andrew.sap.model.entity.ValuesMd
import br.andrew.sap.services.structs.UserFieldsMDService
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile


@Configuration
@Profile("!test")
@ConditionalOnProperty(value = ["fields"], havingValue = "true", matchIfMissing = true)
class PedidoFieldConfiguration(val userFieldsMDService: UserFieldsMDService) {

    init {
        val updatePedido = FieldMd("pedido_update","Atualização pedido","ORDR")
                .also { it.ValidValuesMD = listOf(ValuesMd("0","NÃO"), ValuesMd("1","SIM")) }
        userFieldsMDService.findOrCreate(updatePedido)

        val legadoVendaFutura = FieldMd("legado_vf","Venda Futura Legada?","ORDR")
                .also {
                    it.ValidValuesMD = listOf(ValuesMd("0","NÃO"), ValuesMd("1","SIM"))
                    it.defaultValue = "0"
                }
        userFieldsMDService.findOrCreate(legadoVendaFutura)

        val idPedidoForca = FieldMd("id_pedido_forca","Id Pedido Venda","ORDR").also {
            it.size = 20
        }
        userFieldsMDService.findOrCreate(idPedidoForca)

        val precoNegociado = FieldMd("preco_negociado","Preço Negociado","DRF1", DbType.db_Float)
        userFieldsMDService.findOrCreate(precoNegociado)

        val precoBase = FieldMd("preco_base","Preço base","DRF1", DbType.db_Float)
        userFieldsMDService.findOrCreate(precoBase)

        //Frete negociado com o cliente, o equivalente de preco_negociado para a despesa
        //adicional de frete. DRF3 e a tabela de despesas do rascunho: criar o campo la
        //replica em INV3/RDR3/QUT3/RIN3, do mesmo jeito que DRF1 replica nas linhas.
        //Quando o frete tem ICMS desonerado o DesoneradoService majora o LineTotal a partir
        //desse valor, para que o liquido volte ao que foi negociado.
        val freteNegociado = FieldMd("frete_negociado","Frete Negociado","DRF3", DbType.db_Float)
        userFieldsMDService.findOrCreate(freteNegociado)

        val idForcaVendas = FieldMd("U_id_pedido_forca","Id Força de vendas","OCRD", DbType.db_Numeric)
                .also {
                    it.size = null
                }
        userFieldsMDService.findOrCreate(idForcaVendas)

        val idItemForca = FieldMd("id_item_forca","Id Item Força","DRF1").also {
            it.size = 100
        }
        userFieldsMDService.findOrCreate(idItemForca)


        val fluxoVendaPrazo = FieldMd("fazer_fluxo_prazo","Fazer Fluxo Prazo?","OCRD")
                .also {
                    it.ValidValuesMD = listOf(ValuesMd("0","NÃO"), ValuesMd("1","SIM"))
                    it.defaultValue = "0"
                }
        userFieldsMDService.findOrCreate(fluxoVendaPrazo)


        listOf(
            FieldMd("pix_expira_em","Expiração PIX adiantamento","ODPI", DbType.db_Alpha).also { it.size = 40 },
            FieldMd("pix_textContent","Text Content - PIX","INV6", DbType.db_Memo),
            FieldMd("pix_link","Link - PIX","INV6", DbType.db_Memo),
            FieldMd("pix_reference","Reference - PIX","INV6", DbType.db_Alpha),
            FieldMd("pix_due_date","Due Date - PIX","INV6", DbType.db_Date),
            FieldMd("pix_proxima_consulta_em","Proxima consulta PIX","INV6", DbType.db_Alpha).also { it.size = 40 },
            FieldMd("pix_consulta_final","Consulta final PIX","INV6", DbType.db_Alpha).also { it.size = 1 },
            FieldMd("pix_consultar_ate","Consultar PIX ate","INV6", DbType.db_Alpha).also { it.size = 40 },
            FieldMd("pix_conciliacao","Conciliacao manual do PIX","INV6", DbType.db_Alpha).also { it.size = 254 },
        ).forEach { userFieldsMDService.findOrCreate(it) }

        userFieldsMDService.findOrCreate(
            FieldMd("pix_reference","Reference - PIX","ORCT", DbType.db_Alpha)
        )

        listOf(
            FieldMd("gerar_pix","Gerar Pix?","OPYM")
                .also {
                it.ValidValuesMD = listOf(ValuesMd("0","NÃO"), ValuesMd("1","SIM"))
                it.defaultValue = "0"
            },
            FieldMd("envia_forca","Envia Força?","OPYM")
                .also {
                    it.ValidValuesMD = listOf(ValuesMd("0","NÃO"), ValuesMd("1","SIM"))
                    it.defaultValue = "0"
                }
        ).forEach { userFieldsMDService.findOrCreate(it)}

        listOf(
            FieldMd("publica_forca","Subir Força de venda?","OPLN")
            .also {
                it.ValidValuesMD = listOf(ValuesMd("0","NÃO"), ValuesMd("1","SIM"))
                it.defaultValue = "0"
            },
        ).forEach { userFieldsMDService.findOrCreate(it) }


        listOf(
            FieldMd("idTabela","Id Tabela preco","INV1", DbType.db_Numeric),
        ).forEach { userFieldsMDService.findOrCreate(it) }


        userFieldsMDService.findOrCreate(
            FieldMd("aprovacao_comercial","Comercial Apv?","OINV")
            .also {
                it.ValidValuesMD = listOf(ValuesMd("0","NÃO"), ValuesMd("1","SIM"))
                it.defaultValue = "0";
            })
    }
}
