package br.andrew.sap.services.comercial

import br.andrew.sap.model.sap.documents.base.PixControleData
import br.andrew.sap.model.sap.documents.base.Installment
import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.self.vendafutura.BoletoVf
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.services.documents.textoEmissao
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeFormatter

enum class ClasseAdiantamento { CANCELADO, DEVOLVIDO, APROPRIADO, PAGO, PARCIAL, ABERTO }

@JsonIgnoreProperties(ignoreUnknown = true)
data class AdiantamentoContrato(
    val DocEntry: Int,
    val DocNum: Int,
    val DocDueDate: String,
    val DocTotal: BigDecimal,
    val Cancelado: String,
    val DocStatus: String,
    val Pago: BigDecimal,
    val Apropriado: BigDecimal,
    val Devolvido: Int,
    val PagamentosInvalidos: Int = 0,
    val ApropriacoesInvalidas: Int = 0,
    val DocDate: String? = null,
    /** 1 = credito da devolucao de uma entrega apropriada feita no SAP (EstornoReclassificacaoVendaFuturaService). */
    val CreditoDevolucao: Int = 0,
) {
    init {
        require(PagamentosInvalidos == 0) { "Pagamento sem valor para adiantamento $DocEntry" }
        require(ApropriacoesInvalidas == 0) { "Apropriação sem valor para adiantamento $DocEntry" }
    }
    val ehCreditoDevolucao: Boolean get() = CreditoDevolucao != 0

    fun classe(): ClasseAdiantamento = when {
        Cancelado != "N" -> ClasseAdiantamento.CANCELADO
        Devolvido != 0 -> ClasseAdiantamento.DEVOLVIDO
        Apropriado > BigDecimal.ZERO -> ClasseAdiantamento.APROPRIADO
        // quitado por conciliacao, sem recebimento: nao e titulo em aberto a cobrar nem a devolver
        ehCreditoDevolucao -> ClasseAdiantamento.PAGO
        Pago >= DocTotal.subtract(BigDecimal("0.01")) -> ClasseAdiantamento.PAGO
        Pago > BigDecimal.ZERO -> ClasseAdiantamento.PARCIAL
        else -> ClasseAdiantamento.ABERTO
    }

    /** SQLQueries may return the date as yyyyMMdd or as an ISO date-time. */
    fun vencimento(): LocalDate = dataSap(DocDueDate)

    /** Pago (ou quitado por credito) e ainda sem uso em nota de entrega. Titulo a receber nao tem nada disponivel. */
    fun disponivel(): BigDecimal = when {
        classe() == ClasseAdiantamento.CANCELADO || classe() == ClasseAdiantamento.DEVOLVIDO -> BigDecimal.ZERO
        else -> ((if (DocStatus == "C") DocTotal else Pago) - Apropriado).max(BigDecimal.ZERO)
    }

    /**
     * Quanto do total do contrato este adiantamento ja cobra do cliente. O credito de devolucao e o dinheiro de outro adiantamento, que
     * continua contando inteiro, voltando para ser usado: conta-lo de novo faria o contrato cobrar a menos.
     */
    fun valorConsiderado(): BigDecimal = when {
        ehCreditoDevolucao || classe() == ClasseAdiantamento.CANCELADO -> BigDecimal.ZERO
        classe() == ClasseAdiantamento.DEVOLVIDO -> Pago
        else -> DocTotal
    }
}

/** Accepts both yyyyMMdd (SQLQueries) and ISO yyyy-MM-dd[...] (Service Layer / sap-odbc). */
fun dataSap(valor: String): LocalDate {
    val v = valor.trim()
    return if (v.length >= 8 && v.take(8).all { it.isDigit() }) LocalDate.parse(v.take(8), DateTimeFormatter.BASIC_ISO_DATE)
    else LocalDate.parse(v.take(10))
}

@Service
class AdiantamentoContratoService(private val odbc: OdbcClient) {
    private val mapper = JacksonMappers.kotlin()

    // sap-odbc, nao view: o SQLQueries do Service Layer recusa o CASE e as subconsultas desta consulta.
    fun classificar(idContrato: Int): List<AdiantamentoContrato> =
        odbc.consultar(SqlResource.carregar("odbc/adiantamentos-contrato-classificacao.sql"), mapOf("idContrato" to idContrato), 1000)
            .rows.map { mapper.convertValue(it, AdiantamentoContrato::class.java) }

    /**
     * De onde se contam os prazos da condicao: o dia da primeira emissao do portal, mesmo que o titulo ja tenha saido do contrato.
     * Sem ela, ou se a primeira foi uma equalizacao (que contou da criacao), a criacao do contrato. Refazer os titulos nao pode recomecar o prazo.
     */
    fun inicioDaCondicao(contrato: Contrato): LocalDate =
        odbc.consultar(SqlResource.carregar("odbc/contrato-primeira-emissao.sql"),
            mapOf("cliente" to contrato.U_cardCode, "texto" to textoEmissao(contrato)), 1)
            .rows.firstOrNull()?.get("Data")?.let { dataSap(it.toString()) } ?: dataSap(contrato.U_dataCriacao)

    /**
     * Aviso, nao impedimento, de que o cliente ainda pode pagar o PIX destes adiantamentos: nao ha como cancela-lo no banco, e o pagamento
     * que entrar depois da devolucao vai para a conferencia manual (decisao do usuario de 2026-12-28). So le o SAP; quem pergunta ao
     * banco se ele ja foi pago e a operacao ([ConferenciaPixAdiantamento]).
     */
    fun avisosDoPix(idContrato: Int, adiantamentos: Collection<Int>): List<String> {
        if (adiantamentos.isEmpty()) return emptyList()
        return odbc.consultar(SqlResource.carregar("odbc/pix-adiantamentos.sql"), mapOf("contrato" to idContrato, "docEntries" to adiantamentos.toList()), 1000)
            .rows.mapNotNull { linha ->
                val parcela = Installment(null, 0.0).also {
                    it.U_pix_reference = linha["U_pix_reference"]?.toString()
                    it.U_pix_consultar_ate = linha["U_pix_consultar_ate"]?.toString()
                    // coluna de data: vem com a hora zerada, e o PIX vale ate o fim do dia
                    it.U_pix_due_date = linha["U_pix_due_date"]?.toString()?.take(10)
                }
                if (!temPixPotencialmenteValido(listOf(parcela))) null
                else avisoPixValido(linha["DocNum"])
            }.distinct()
    }

    /**
     * Os boletos da aba Adiantamentos, uma linha por parcela, sem passar pelo Service Layer: la eram uma leitura da lista, uma por
     * adiantamento e uma do status, em fila, e uma so que ficasse presa segurava a aba inteira.
     */
    fun boletos(idContrato: Int): List<BoletoVf> {
        val linhas = odbc.consultar(SqlResource.carregar("odbc/adiantamentos-contrato-aba.sql"), mapOf("idContrato" to idContrato), 1000).rows
        // Informativo: valor invalido num adiantamento deixa a aba sem usado/disponivel, mas ela abre
        val classificados = try { linhas.map { mapper.convertValue(it, AdiantamentoContrato::class.java) }.associateBy { it.DocEntry } } catch (e: Exception) {
            logger.warn("Contrato {}: usado/disponivel dos adiantamentos indisponivel", idContrato, e)
            mapOf()
        }
        return linhas.map { linha ->
            boleto(linha).also { b -> classificados[b.DocEntry]?.let { b.ValorUsado = it.Apropriado; b.ValorDisponivel = it.disponivel() } }
        }
    }

    private fun boleto(linha: Map<String, Any?>): BoletoVf {
        fun texto(coluna: String) = linha[coluna]?.toString()
        fun valor(coluna: String) = texto(coluna)?.toDoubleOrNull()
        return BoletoVf().also {
            it.DocEntry = texto("DocEntry")?.toInt()
            it.DocNum = texto("DocNum")
            it.DocDueDate = (texto("ParcelaVencimento") ?: texto("DocDueDate"))?.let { data -> dataSap(data).toString() }
            // o Service Layer sempre manda ao menos uma casa decimal
            it.DocTotal = texto("DocTotal")?.toBigDecimal()?.let { total -> total.setScale(maxOf(total.stripTrailingZeros().scale(), 1)).toPlainString() }
            it.DocStatus = texto("DocStatus")
            it.devolucao = texto("Devolucao")
            it.recebimento = texto("Recebimento")
            it.PaidToDate = valor("PaidToDate")
            it.aplicaPagamento(it)
            it.InstallmentId = texto("InstallmentId")?.toInt()
            it.U_QrCodePix = texto("U_QrCodePix")
            it.U_pix_textContent = texto("U_pix_textContent")
            it.U_pix_link = texto("U_pix_link")
            it.U_pix_reference = texto("U_pix_reference")
            it.U_pix_proxima_consulta_em = texto("U_pix_proxima_consulta_em")
            it.U_pix_consultar_ate = texto("U_pix_consultar_ate")
            it.U_pix_due_date = it.U_pix_consultar_ate
            it.ValorTitulo = valor("ParcelaTotal") ?: valor("DocTotal") ?: 0.0
            it.ValorTotal = it.ValorTitulo
            it.ValorCobradoPix = br.andrew.sap.model.sap.documents.base.ValorBrCode.ler(it.U_pix_textContent)
        }
    }

    private companion object {
        val logger: Logger = LoggerFactory.getLogger(AdiantamentoContratoService::class.java)
    }
}
