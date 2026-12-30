package br.andrew.sap.services.comercial

import br.andrew.sap.model.sap.cadastro.SalePerson
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.TipoFrete
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.cadastro.SalesPersonsService
import br.andrew.sap.services.integracao.EmailAdrres
import br.andrew.sap.services.integracao.From
import br.andrew.sap.services.integracao.MailService
import br.andrew.sap.services.integracao.MyMailMessage
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.slf4j.LoggerFactory
import br.andrew.sap.services.documents.OrdersService
import br.andrew.sap.services.rastreio.CamposPortal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service

/** Quem recebe o aviso: [para] e o destinatario principal, [copia] vai em CC. */
internal data class DestinatarioAviso(val para: EmailAdrres, val copia: List<EmailAdrres> = listOf())

/**
 * Avisa a ultima pessoa que gravou o pedido de origem no SAP ou, sem ela, o vendedor (ver
 * [resolverDestinatarioAviso]) quando o contrato nasce com Incoterms e frete que nao batem:
 *  - entrega sem valor de frete;
 *  - retirada com valor de frete;
 *  - pedido sem Incoterms ou com Incoterms invalido (tipo indefinido, ver [TipoFrete.doIncoterms]).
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
    private val env: SapEnvrioment,
    /**
     * USER_CODEs (separados por virgula) que nao sao pessoa e nunca recebem o aviso. O usuario do
     * Service Layer (sap.service.layer.user) entra sempre, configurado ou nao. Candidato a incluir,
     * a confirmar com o negocio: SECADOR.SN (USERID 161 em producao).
     */
    @Value("\${venda-futura.aviso.usuarios-tecnicos:manager}") usuariosTecnicosConfigurados: String = "manager",
) {
    private val log = LoggerFactory.getLogger(AvisoTipoFreteContratoService::class.java)

    /** Le o U_portal_alterado_* do pedido. Opcional so para os testes que montam o servico na mao. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    var pedidos: OrdersService? = null

    /** Em maiusculas, sem repeticao, com o usuario de integracao primeiro. */
    internal val usuariosTecnicos: List<String> = (listOf(env.user) + usuariosTecnicosConfigurados.split(","))
        .map { it.trim().uppercase() }
        .filter { it.isNotEmpty() }
        .distinct()

    /**
     * saveOnly devolve o contrato ja existente quando o fechamento do pedido falhou, e o schedule
     * roda a cada 30s: sem isso o usuario receberia o mesmo aviso em laco. Em memoria de proposito
     * (no pior caso um reboot repete um aviso).
     */
    private val avisados: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    fun inconsistencia(tipo: TipoFrete, frete: Double): String? = when {
        tipo == TipoFrete.INDEFINIDO -> "o pedido de origem não tem Incoterms válido (vazio ou fora de 0 a 9), então não dá para saber se é entrega ou retirada"
        tipo == TipoFrete.ENTREGA && frete <= 0.0 -> "o contrato é de entrega (Incoterms diferente de 9) mas não tem valor de frete"
        tipo == TipoFrete.RETIRADA && frete > 0.0 -> "o contrato é de retirada (Incoterms 9) mas tem valor de frete"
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
            val destinatario = resolverDestinatarioAviso(contrato)
            if (destinatario == null) {
                log.warn("Pedido {} sem usuario do SAP nem vendedor com e-mail valido: aviso de frete do contrato {} nao enviado", contrato.U_orderDocEntry, numero)
                return
            }
            mail.sendEmail(MyMailMessage(listOf(destinatario.para), "Contrato de venda futura $numero: conferir frete",
                corpo(contrato, tipo, motivo), From.COMERCIAL, destinatario.copia))
        } catch (e: Exception) {
            log.warn("Falha ao avisar frete inconsistente do contrato {} (pedido {}): {}", contrato.DocEntry, contrato.U_orderDocEntry, e.message)
        }
    }

    internal fun corpo(contrato: Contrato, tipo: TipoFrete, motivo: String): String = """
        |O contrato de venda futura ${contrato.DocEntry}, criado a partir do pedido ${contrato.U_orderDocEntry}, foi gerado com frete inconsistente: $motivo.
        |
        |Tipo de frete: $tipo
        |Valor do frete: ${contrato.U_valorFrete.toBigDecimal().emReais()}
        |
        |Enquanto isso não for corrigido, a troca de produtos desse contrato fica bloqueada. Confira o pedido e acione o comercial para ajustar o contrato.
        """.trimMargin()

    /**
     * Em ordem: quem alterou o pedido por ultimo - pelo portal (U_portal_alterado_*, gravado pelo CarimboPortal)
     * ou direto no SAP (ultima versao de uma pessoa), o mais recente dos dois -, depois o outro, com o vendedor
     * em copia; sem nenhum deles com e-mail valido, o vendedor do contrato; sem nada, null (so log).
     */
    internal fun resolverDestinatarioAviso(contrato: Contrato): DestinatarioAviso? {
        val vendedor = emailDoVendedor(contrato.U_vendedor)
        val usuario = listOfNotNull(ultimoAlteradorPortal(contrato.U_orderDocEntry), ultimoUsuarioHumano(contrato.U_orderDocEntry))
            // sem hora conhecida fica por ultimo; empate ou nenhuma hora mantem a ordem acima
            .sortedByDescending { it.momento ?: LocalDateTime.MIN }
            .firstNotNullOfOrNull { it.email }
            ?: return vendedor?.let { DestinatarioAviso(it) }
        return DestinatarioAviso(usuario, listOfNotNull(vendedor).filterNot { it.email.equals(usuario.email, ignoreCase = true) })
    }

    private data class Alteracao(val email: EmailAdrres?, val momento: LocalDateTime?)

    /** Falha na consulta conta como "ninguem encontrado": o aviso ainda sai para o vendedor. */
    private fun ultimoUsuarioHumano(pedido: Int): Alteracao? = try {
        val (sql, params) = consultaUltimoUsuarioHumano(pedido)
        odbc.consultar(sql, params, 1).rows.firstOrNull()?.let {
            Alteracao(it["Email"]?.toString().paraEmail(), momentoSap(it["Data"], it["Hora"]))
        }
    } catch (e: Exception) {
        log.warn("Falha ao buscar o ultimo usuario do pedido {}: {}", pedido, e.message)
        null
    }

    /** Pedido antigo, sem o campo ou de fora do portal: null. Falha aqui nunca impede o aviso. */
    private fun ultimoAlteradorPortal(pedido: Int): Alteracao? = try {
        pedidos?.getById(pedido)?.tryGetValue<CamposPortal>()
            ?.takeIf { !it.alteradoPor.isNullOrBlank() }
            ?.let { Alteracao(it.alteradoEmail.paraEmail(), it.alteradoEm()) }
    } catch (e: Exception) {
        log.warn("Falha ao ler o usuario do portal do pedido {}: {}", pedido, e.message)
        null
    }

    /**
     * O sap-odbc so liga valor escalar, entao a lista vira um bind por usuario. Os nomes dos binds sao
     * gerados aqui (usuarioTecnico0, 1...); o USER_CODE vai so como valor, nunca no texto da query.
     *
     * Lista vazia (sap.service.layer.user e a propriedade em branco) viraria NOT IN (), SQL invalido, e a
     * falha cairia em "ninguem encontrado". Vai entao um bind so, com texto vazio: nenhum USER_CODE e vazio,
     * entao ninguem e excluido, e a query continua a mesma.
     */
    internal fun consultaUltimoUsuarioHumano(pedido: Int): Pair<String, Map<String, Any?>> {
        val valores = usuariosTecnicos.ifEmpty { listOf("") }
        val binds = valores.indices.map { "usuarioTecnico$it" }
        val sql = SqlResource.carregar("odbc/pedido-ultimo-usuario-humano.sql")
            .replace(":usuariosTecnicos", binds.joinToString(", ") { ":$it" })
        return sql to (mapOf<String, Any?>("pedido" to pedido) + binds.zip(valores))
    }

    private fun emailDoVendedor(codigo: Int): EmailAdrres? = try {
        vendedores.getById(codigo).tryGetValue<SalePerson>().getEmailAdress().paraEmail()
    } catch (e: Exception) {
        null
    }

    companion object {
        /**
         * UpdateDate (data, as vezes com hora zerada) + UpdateTS (HHMMSS como numero: 93015 = 09:30:15) da versao.
         * Mesmo relogio do U_portal_alterado_em (fuso do negocio), conferir em HMG. Sem hora, conta o inicio do dia.
         */
        internal fun momentoSap(data: Any?, hora: Any?): LocalDateTime? {
            val dia = data?.toString()?.trim()?.take(10)?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: return null
            val hhmmss = hora?.toString()?.trim()?.substringBefore('.')?.toIntOrNull()
                ?.takeIf { it in 0..235959 && it % 100 < 60 && it / 100 % 100 < 60 }
                ?: return dia.atStartOfDay()
            return dia.atTime(LocalTime.of(hhmmss / 10000, hhmmss / 100 % 100, hhmmss % 100))
        }
    }

    private fun String?.paraEmail(): EmailAdrres? =
        this?.trim()?.takeIf { it.isNotEmpty() }?.let { runCatching { EmailAdrres(it) }.getOrNull() }
}
