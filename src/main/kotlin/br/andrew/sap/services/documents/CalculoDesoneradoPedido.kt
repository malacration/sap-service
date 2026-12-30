package br.andrew.sap.services.documents

import br.andrew.sap.infrastructure.json.asTextJackson2
import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.impostos.ImpostosDesonerados
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.services.abstracts.EntitiesService
import br.andrew.sap.services.comercial.emReais
import br.andrew.sap.services.logistica.CarregamentoService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.springframework.stereotype.Component
import org.springframework.web.client.HttpClientErrorException
import java.math.BigDecimal

/** O pedido continua pendente ate alguem mudar o desconto: esperar nao resolve. */
class DescontoNoCabecalhoException(documento: String, causa: Throwable? = null, motivoSap: String? = null) : Exception(
    "$documento tem desconto no cabeçalho e o ICMS desonerado não pode ser calculado assim. " +
        "Remova o desconto do cabeçalho ou coloque-o no preço negociado.", causa) {
    /** Para o log: o motivo do SAP nao vai na mensagem, que o usuario le. */
    val paraLog: String = message + motivoSap?.let { " Recusa do SAP: $it" }.orEmpty()

    /** false = a conta daqui ja mostrou que o total nao e o negociado, sem tentar gravar. */
    val recusadoPeloSap: Boolean = motivoSap != null
}

/** O SAP leu o documento calculado e recusou: esperar nao resolve, alguem precisa mudar o pedido. */
class CalculoRecusadoException(rotulo: String, val documento: Document, val motivo: String, causa: Throwable) :
    Exception("$rotulo teve o calculo do ICMS desonerado recusado pelo SAP: $motivo", causa)

/** Documento que espera o calculo, com as tabelas dele no HANA. */
enum class OrigemDesonerado(val rotulo: String, val cabecalho: String, val linhas: String) {
    PEDIDO("O Pedido", "ORDR", "RDR"),
    COTACAO("A Cotação", "OQUT", "QUT"),
    RASCUNHO("O Rascunho", "ODRF", "DRF"),
}

/** Calculo do ICMS desonerado do pedido novo (U_pedido_update = '1'): o mesmo no job e antes de faturar. */
@Component
class CalculoDesoneradoPedido(private val desonerado: DesoneradoService, private val pedidos: OrdersService,
                              private val impostos: ImpostosDesonerados, private val odbc: OdbcClient) {

    /** So pedidos abertos de filiais que calculam; a marca pode ficar em '1' nos outros. */
    fun pendente(pedido: Document): Boolean =
        pedido.DocumentStatus == DocumentStatus.bost_Open && pedido.Cancelled != Cancelled.tYES &&
            pedido.isCalculaDesonaerado() && calculaNaFilial(pedido)

    /** Filial em que o preco do pedido e majorado pelo ICMS desonerado. */
    fun calculaNaFilial(pedido: Document): Boolean = pedido.getBPL_IDAssignedToInvoice().toIntOrNull() in impostos.filiais

    /**
     * Com desconto no cabecalho o calculo nao roda: cobraria do cliente o preco cheio. Se o total ja e o negociado, o pedido esta
     * calculado (o proprio calculo deixa o residuo ali) e so a marca sai. Se nao e, nada e gravado e o pedido segue pendente:
     * ninguem libera na mao (decisao do usuario de 2026-12-28).
     */
    fun calcular(pedido: Document): Boolean = calcular(pedido, OrigemDesonerado.PEDIDO, pedidos)

    /** Cotacao e rascunho seguem a mesma regra: a marca vai com eles para o pedido, que com '0' nunca mais seria calculado. */
    fun calcular(documento: Document, origem: OrigemDesonerado, servico: EntitiesService<*>): Boolean =
        calcular(documento.docEntry!!, origem, servico)

    /**
     * O documento inteiro volta para o SAP: le agora, e nao na lista do job, e grava so se ninguem mudou depois da leitura. Senao uma
     * edicao, ou a retirada da ordem de carregamento, feita segundos antes seria desfeita. false = mudou no meio, nada gravado: segue pendente.
     */
    private fun calcular(docEntry: Int, origem: OrigemDesonerado, servico: EntitiesService<*>): Boolean {
        val id = docEntry.toString()
        val (dados, etag) = servico.getByIdComEtag(docEntry)
        if (etag == null && semEtagAvisado.compareAndSet(false, true))
            logger.warn("O Service Layer nao mandou o ETag de {} {}: o calculo do ICMS desonerado grava sem conferir se o documento mudou", origem.rotulo, id)
        val documento = dados.tryGetValue<Document>()
        if (!pendente(documento)) return true
        val rotulo = "${origem.rotulo} ${documento.docNum ?: id}"
        if ((documento.discountPercent ?: 0.0) == 0.0) {
            // Fora do try: um 400 nas leituras do calculo nao e recusa do pedido.
            val calculado = desonerado.aplicaDesonerado(documento, rascunho = origem == OrigemDesonerado.RASCUNHO)
            try {
                return servico.updateIfMatch(calculado, id, etag)
            } catch (e: HttpClientErrorException.BadRequest) {
                throw recusa(rotulo, documento, e)
            }
        }
        if (!totalNegociado(docEntry, origem)) throw DescontoNoCabecalhoException(rotulo)
        try {
            return servico.updateIfMatch(mapOf("U_pedido_update" to "0"), id, etag)
        } catch (e: HttpClientErrorException.BadRequest) {
            // O SAP recusa alterar pedido comum com desconto acima da folga ("Desconto nao permitido"), mesmo com o total certo.
            // Recusa por outro motivo segue com o motivo dela: mudar o desconto nao resolveria.
            val motivo = motivoSap(e)
            if (!RECUSA_DO_DESCONTO.containsMatchIn(motivo)) throw recusa(rotulo, documento, e)
            throw DescontoNoCabecalhoException(rotulo, e, motivo)
        }
    }

    /**
     * Mesma conta e mesma folga do erro 88. O erro 88 dispensa cliente que e filial nossa: aqui ele tambem precisa conferir.
     * Sem preco negociado, ou so com linhas sem cobranca, nao ha com o que comparar: segue pendente.
     */
    private fun totalNegociado(documento: Int, origem: OrigemDesonerado): Boolean {
        val sql = SqlResource.carregar("odbc/pedido-total-negociado.sql")
            .replace("\"ORDR\"", "\"${origem.cabecalho}\"").replace("\"RDR", "\"${origem.linhas}")
        val linha = odbc.consultar(sql, mapOf("pedido" to documento), 1).rows.singleOrNull() ?: return false
        fun valor(coluna: String) = BigDecimal(linha[coluna].toString())
        return valor("LinhasNegociadas").signum() > 0 &&
            (valor("Esperado") - valor("Total")).abs() <= valor("Tolerancia")
    }

    /**
     * O SAP recusa a nota de pedido ainda pendente (SBO_SP_VALIDACAO_FINANCEIRA, erro 89): quem vai faturar calcula na hora, sem esperar o
     * job de 15 s. O job pode ter calculado antes; se ele calcular no meio e a gravacao falhar, tambem serve.
     */
    fun garantir(docEntry: Int) {
        val falha = try {
            if (calcular(docEntry, OrigemDesonerado.PEDIDO, pedidos)) return
            IllegalStateException("O pedido $docEntry mudou durante o calculo do ICMS desonerado")
        } catch (e: Exception) { e }
        if (pendente(pedidos.getById(docEntry).tryGetValue<Document>())) throw falha
    }

    /** Outro usuario gravando o mesmo registro (-2039) passa sozinho: continua sendo falha comum. */
    private fun recusa(rotulo: String, documento: Document, e: HttpClientErrorException): Exception =
        if (GRAVACAO_CONCORRENTE.containsMatchIn(e.responseBodyAsString)) e
        else CalculoRecusadoException(rotulo, documento, motivoSap(e), e)

    /** A recusa do calculo do pedido para quem vai faturar: por que e o que fazer. So le o SAP aqui, e nao a cada tentativa do job. */
    fun explicar(recusa: CalculoRecusadoException): String {
        val pedido = recusa.documento
        val id = pedido.docEntry!!
        fun linhas(arquivo: String) = odbc.consultar(SqlResource.carregar(arquivo), mapOf("pedidos" to listOf(id)), 1000).rows
        fun inteiro(v: Any?) = v.toString().toBigDecimal().toInt()
        // Sem o sap-odbc a causa exata fica de fora, mas o motivo do SAP continua valendo.
        fun conferir(o: () -> Boolean) = try { o() } catch (e: Exception) { logger.warn("Causa da recusa do ICMS desonerado nao conferida no pedido {}", id, e); false }
        val inicio = "O SAP recusou o cálculo do ICMS desonerado do Pedido ${pedido.docNum ?: id}"
        val (negociado, total) = TOTAL_DIVERGENTE.find(recusa.motivo)?.destructured
            ?.let { (a, b) -> a.toBigDecimalOrNull() to b.toBigDecimalOrNull() } ?: (null to null)
        val valores = if (negociado != null && total != null) "valor negociado ${negociado.emReais()}, total do pedido ${total.emReais()}" else null
        // So a recusa do total ou do desconto se resolve com um pedido novo: titulo vencido, por exemplo, recusaria o novo tambem.
        val recusaDoTotal = valores != null || RECUSA_DO_DESCONTO.containsMatchIn(recusa.motivo)
        return when {
            recusaDoTotal && conferir { CarregamentoService.faturadoEmParteComDesonerado(pedido,
                linhas("odbc/linhas-com-destino.sql").map { inteiro(it["DocEntry"]) to inteiro(it["LineNum"]) }.toSet()) } ->
                "$inicio: ele já tem produto faturado e não pode mais ser recalculado${valores?.let { " ($it)" }.orEmpty()}. " +
                    "Feche o pedido no SAP e faça um pedido novo com o que falta faturar."
            valores == null -> "$inicio: ${recusa.motivo.trim().takeIf { it.isNotEmpty() && !it.startsWith("<") }?.trimEnd('.')?.take(200) ?: "motivo não informado"}. " +
                "Resolva o motivo e tente novamente; se não conseguir, procure a Tecnologia."
            conferir { linhas("odbc/frete-desonerado-pedidos.sql").isNotEmpty() } ->
                "$inicio: o frete tem ICMS desonerado e está sem valor negociado ($valores). Preencha o frete negociado no pedido e tente novamente."
            else -> "$inicio: o total é diferente do valor negociado ($valores). Corrija os preços ou o frete do pedido e tente novamente."
        }
    }

    private val semEtagAvisado = java.util.concurrent.atomic.AtomicBoolean()

    companion object {
        private val logger = org.slf4j.LoggerFactory.getLogger(CalculoDesoneradoPedido::class.java)
        private val GRAVACAO_CONCORRENTE = Regex("-2039|another user", RegexOption.IGNORE_CASE)

        /** Texto do erro 88 (SBO_SP_VALIDACAO_VENDA). */
        private val TOTAL_DIVERGENTE = Regex("""\(88\).*?Esperado (-?[\d.]+), encontrado (-?[\d.]+)""")

        /** Recusas do SAP por desconto ou total: SBO_SP_TransactionNotification_Rovema e erro 88 da SBO_SP_VALIDACAO_VENDA. */
        private val RECUSA_DO_DESCONTO = Regex("desconto n\\S+ permitido|desconto divergente|desconto deve ser informado na linha|" +
            "diverge do valor negociado", RegexOption.IGNORE_CASE)

        /** error.message.value do Service Layer; sem ele, o corpo como veio. */
        private fun motivoSap(e: HttpClientErrorException): String = runCatching {
            JacksonMappers.plain().readTree(e.responseBodyAsString).path("error").path("message").path("value").asTextJackson2()
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: e.responseBodyAsString

        /** Trecho fixo da mensagem do erro 89. */
        fun recusouPendente(mensagem: String?) = mensagem?.contains("calculando o ICMS desonerado") == true
    }
}
