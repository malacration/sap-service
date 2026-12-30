package br.andrew.sap.services.comercial

import br.andrew.sap.model.bank.PaymentMethod
import br.andrew.sap.model.sap.documents.OrderSales
import br.andrew.sap.model.sap.partner.Address
import br.andrew.sap.model.sap.partner.BusinessPartner
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.services.bank.PaymentTermsTypesService
import br.andrew.sap.services.bank.WizardPaymentMethodService
import br.andrew.sap.services.cadastro.BusinessPartnersService
import br.andrew.sap.services.comercial.correcao.Leitura
import br.andrew.sap.services.documents.OrdersService
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service

/**
 * Dados da negociacao que vao na minuta do contrato de venda futura: forma de pagamento e
 * parcelamento. O contrato nao guarda a forma; ela e a condicao vem do pedido que o originou
 * (U_orderDocEntry) - a mesma fonte que createAdiantamentoBycontrato usa para emitir os boletos, entao
 * a quantidade de parcelas da minuta e a quantidade de boletos que serao emitidos.
 */
@Service
class NegociacaoContratoService(
    private val contratoService: ContratoVendaFuturaService,
    private val orderService: OrdersService,
    private val paymentTermsTypesService: PaymentTermsTypesService,
    private val wizardPaymentMethodService: WizardPaymentMethodService,
    private val condicaoPagamentoContratoService: CondicaoPagamentoContratoService,
    private val clientes: BusinessPartnersService,
) {

    private val logger = LoggerFactory.getLogger(NegociacaoContratoService::class.java)

    fun negociacao(docEntry: Int): NegociacaoContrato {
        val contrato = contratoService.getById(docEntry).tryGetValue<Contrato>()
        val cliente = Leitura { cliente(contrato) }
        val pedido = orderService.getById(contrato.U_orderDocEntry).tryGetValue<OrderSales>()
        //so a condicao do pedido, sem cair na do contrato: e dela que a emissao dos boletos tira as
        //parcelas, e sem ela a emissao falha - a minuta nao pode prometer parcelas que nao vao sair
        val condicao = pedido.paymentGroupCode
        val forma = pedido.paymentMethod?.takeIf { it.isNotBlank() }
        return NegociacaoContrato(
            formaPagamentoCodigo = forma,
            formaPagamento = forma?.let { descricaoForma(it) ?: it },
            condicaoPagamentoCodigo = condicao,
            condicaoPagamento = condicao?.let { condicaoPagamentoContratoService.nome(it) },
            quantidadeParcelas = condicao?.let { quantidadeParcelas(it) },
            cliente = cliente.ler(),
        )
    }

    /** Sem o cadastro a minuta sai com as linhas em branco, para preencher a mao; a negociacao continua valendo. */
    private fun cliente(contrato: Contrato): ClienteMinuta? = try {
        val codigo = contrato.U_cardCode.replace("'", "''")
        ClienteMinuta.de(clientes.getById("'$codigo'").tryGetValue<BusinessPartner>(), contrato.U_Localidade)
    } catch (e: Exception) {
        logger.warn("Contrato {}: cadastro do cliente nao lido para a minuta", contrato.DocEntry, e)
        null
    }

    /** A vista (-1) nao tem linhas em CTG1; condicao sem linha tambem e pagamento unico. */
    fun quantidadeParcelas(condicao: Int): Int {
        if(condicao == CondicaoPagamentoContratoService.A_VISTA)
            return 1
        return paymentTermsTypesService.getParcelas(condicao).size.coerceAtLeast(1)
    }

    private fun descricaoForma(codigo: String): String? {
        return try {
            wizardPaymentMethodService.getById("'${codigo.replace("'", "''")}'").tryGetValue<PaymentMethod>().Description
        } catch (e: Exception) {
            logger.warn("Nao foi possivel carregar a descricao da forma de pagamento [$codigo]", e)
            null
        }
    }
}

data class NegociacaoContrato(
    val formaPagamentoCodigo: String?,
    val formaPagamento: String?,
    val condicaoPagamentoCodigo: Int?,
    val condicaoPagamento: String?,
    val quantidadeParcelas: Int?,
    /** Nulo quando o cadastro nao pode ser lido. */
    val cliente: ClienteMinuta? = null,
)

/** So o que a minuta imprime do cliente; o cadastro inteiro (credito, contatos, referencias) nao vai junto. */
data class ClienteMinuta(val codigo: String?, val nome: String?, val cpfCnpj: String?, val enderecoEntrega: EnderecoMinuta?) {
    companion object {
        fun de(cliente: BusinessPartner, localidade: Int?): ClienteMinuta {
            val fiscal = cliente.getBPFiscalTaxIDCollection().orEmpty().firstNotNullOfOrNull { documento(it.TaxId0, it.TaxId4) }
            return ClienteMinuta(cliente.cardCode, cliente.cardName, documento(cliente.TaxId0, cliente.TaxId4) ?: fiscal,
                cliente.enderecosEntrega().padrao(localidade)?.let(EnderecoMinuta::de))
        }

        private fun documento(cnpj: String?, cpf: String?) = cnpj?.ifBlank { null } ?: cpf?.ifBlank { null }
    }
}

/** [logradouro] ja vem com o tipo ("RUA DAS FLORES"). */
data class EnderecoMinuta(val logradouro: String?, val numero: String?, val bairro: String?, val cidade: String?, val estado: String?) {
    companion object {
        fun de(e: Address) = EnderecoMinuta(
            listOfNotNull(e.typeOfAddress.takeIf { it != "none" }, e.Street).filter { it.isNotBlank() }.joinToString(" ").ifBlank { null },
            e.StreetNo, e.Block, e.City, e.State)
    }
}
