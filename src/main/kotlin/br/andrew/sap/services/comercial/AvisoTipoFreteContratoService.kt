package br.andrew.sap.services.comercial

import br.andrew.sap.model.sap.cadastro.SalePerson
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.TipoFrete
import br.andrew.sap.services.cadastro.SalesPersonsService
import br.andrew.sap.services.integracao.EmailAdrres
import br.andrew.sap.services.integracao.From
import br.andrew.sap.services.integracao.MailService
import br.andrew.sap.services.integracao.MyMailMessage
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service

/**
 * Avisa o ultimo usuario do SAP que atualizou o pedido de origem (UserSign2; sem ele, quem criou),
 * com o vendedor (e-mail do OSLP) em copia, quando o contrato nasce com Incoterms e frete que nao batem:
 *  - entrega sem valor de frete;
 *  - retirada com valor de frete;
 *  - pedido sem Incoterms (tipo indefinido).
 *
 * So avisa: nao bloqueia a criacao do contrato (a TN da venda futura nao ganhou bloqueio novo).
 * Quem barra e a troca, que recusa contrato nessas condicoes. O e-mail leva so numero de contrato
 * e pedido, tipo e frete; nenhum dado do cliente.
 */
@Service
class AvisoTipoFreteContratoService(
    private val vendedores: SalesPersonsService,
    private val mail: MailService,
    private val odbc: OdbcClient,
) {
    private val log = LoggerFactory.getLogger(AvisoTipoFreteContratoService::class.java)

    /**
     * saveOnly devolve o contrato ja existente quando o fechamento do pedido falhou, e o schedule
     * roda a cada 30s: sem isso o usuario receberia o mesmo aviso em laco. Em memoria de proposito
     * (no pior caso um reboot repete um aviso).
     */
    private val avisados: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    fun inconsistencia(tipo: TipoFrete, frete: Double): String? = when {
        tipo == TipoFrete.INDEFINIDO -> "o pedido de origem nao tem Incoterms, entao nao da para saber se e entrega ou retirada"
        tipo == TipoFrete.ENTREGA && frete <= 0.0 -> "o contrato e de entrega (Incoterms diferente de 9) mas nao tem valor de frete"
        tipo == TipoFrete.RETIRADA && frete > 0.0 -> "o contrato e de retirada (Incoterms 9) mas tem valor de frete"
        else -> null
    }

    /** Best effort: falha ao avisar nunca impede o contrato de nascer. */
    fun avisar(contrato: Contrato) {
        try {
            val tipo = TipoFrete.from(contrato.U_tipoFrete) ?: TipoFrete.INDEFINIDO
            val motivo = inconsistencia(tipo, contrato.U_valorFrete) ?: return
            val numero = contrato.DocEntry
            if (numero != null && !avisados.add(numero)) return
            log.warn("Contrato de venda futura {} (pedido {}) com frete inconsistente: {}", numero, contrato.U_orderDocEntry, motivo)
            val email = emailDoUltimoUsuario(contrato.U_orderDocEntry)
            if (email == null) {
                log.warn("Ultimo usuario do pedido {} sem e-mail valido no SAP: aviso de frete do contrato {} nao enviado", contrato.U_orderDocEntry, numero)
                return
            }
            val copia = listOfNotNull(emailDoVendedor(contrato.U_vendedor)).filterNot { it.email.equals(email.email, ignoreCase = true) }
            mail.sendEmail(MyMailMessage(listOf(email), "Contrato de venda futura $numero: conferir frete", corpo(contrato, tipo, motivo), From.COMERCIAL, copia))
        } catch (e: Exception) {
            log.warn("Falha ao avisar frete inconsistente do contrato {} (pedido {}): {}", contrato.DocEntry, contrato.U_orderDocEntry, e.message)
        }
    }

    internal fun corpo(contrato: Contrato, tipo: TipoFrete, motivo: String): String = """
        |O contrato de venda futura ${contrato.DocEntry}, criado a partir do pedido ${contrato.U_orderDocEntry}, foi gerado com frete inconsistente: $motivo.
        |
        |Tipo de frete: $tipo
        |Valor do frete: R$ ${"%.2f".format(contrato.U_valorFrete)}
        |
        |Enquanto isso nao for corrigido, a troca de produtos desse contrato fica bloqueada. Confira o pedido e acione o comercial para ajustar o contrato.
        """.trimMargin()

    /** Falha na consulta propaga para o catch de avisar(), que registra a causa. */
    private fun emailDoUltimoUsuario(pedido: Int): EmailAdrres? =
        odbc.consultar(SqlResource.carregar("odbc/pedido-ultimo-usuario-email.sql"), mapOf("pedido" to pedido), 1)
            .rows.firstOrNull()?.get("Email")?.toString().paraEmail()

    private fun emailDoVendedor(codigo: Int): EmailAdrres? = try {
        vendedores.getById(codigo).tryGetValue<SalePerson>().getEmailAdress().paraEmail()
    } catch (e: Exception) {
        null
    }

    private fun String?.paraEmail(): EmailAdrres? =
        this?.trim()?.takeIf { it.isNotEmpty() }?.let { runCatching { EmailAdrres(it) }.getOrNull() }
}
