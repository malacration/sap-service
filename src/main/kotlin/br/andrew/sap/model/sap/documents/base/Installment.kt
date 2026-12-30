package br.andrew.sap.model.sap.documents.base

import br.andrew.sap.model.bankplus.Boleto
import br.andrew.sap.model.sap.comercial.ReconciliationRow
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.uzzipay.DataRetonroPixQrCode
import br.andrew.sap.model.uzzipay.RequestPixDueDate
import br.andrew.sap.model.uzzipay.RequestPixImmediate
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.annotation.JsonNaming
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit.MINUTES
import kotlin.math.abs

@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
class Installment(
    @JsonProperty("DueDate") private val _dueDate : LocalDate?, val total : Double) {

    var Status : DocumentStatus? = null
    var InstallmentId : Int? = null
    var PaymentOrdered : String? = null
    var Percentage : String? = null
    val TotalFC : Double? = null
    var U_QrCodePix : String? = null
    var U_pix_textContent : String? = null
    var U_pix_link : String? = null
    var U_pix_reference : String? = null
    var U_pix_due_date : String? = null
    var U_pix_consulta_final: String? = null
    /** Por que o PIX pago espera a conciliação manual. Vale com U_pix_consulta_final = M, ou como registro do recebimento feito à mão. */
    var U_pix_conciliacao: String? = null
    var U_pix_proxima_consulta_em : String? = null
    var U_pix_consultar_ate : String? = null

    var DocEntry : Int? = null

    /** O que falta pagar desta parcela, quando ja lido do SAP: o Service Layer nao manda o pago por parcela. Nulo = o total. */
    @JsonIgnore
    var valorEmAberto : BigDecimal? = null

    /** O valor do titulo no PIX, sem juros. */
    @JsonIgnore
    fun valorACobrar(): BigDecimal = valorEmAberto ?: BigDecimal.valueOf(total)

    private var valorPixEmitido : BigDecimal? = null

    /**
     * Quanto o PIX que esta nesta parcela cobra, com juros: o pedido, se acabou de sair, ou o escrito no proprio codigo. O saldo
     * de hoje nao serve, porque o PIX emitido antes de um pagamento parcial continua cobrando o valor antigo. Nulo = sem PIX ou nao se sabe.
     */
    @JsonIgnore
    fun valorCobradoPix(): BigDecimal? = valorPixEmitido ?: ValorBrCode.ler(U_pix_textContent)

    fun getReconciliationRow(transId : Int, transRowId : Int, shortName: String? = null): InstallmentRow {
        return InstallmentRow(transId, transRowId, total, shortName)

    }

    val dueDate : String?
        get() = if(_dueDate == null) null else _dueDate.format(DateTimeFormatter.ofPattern("yyyy-MM-dd"))

    fun createExternalIdentifier(document : Document): String {
        return  "Num${document.docNum}" +
                "-Entry${document.docEntry}" +
                "-ins:${this.InstallmentId}" +
                "-${document.docObjectCode}" +
                "-"+System.currentTimeMillis()
    }

    fun setPix(
        request: RequestPixDueDate,
        chave: DataRetonroPixQrCode,
        dataReferencia: OffsetDateTime = PixControleData.agora()
    ): Installment {
        applyPixData(chave, request.getDueDate(), dataReferencia)
        valorPixEmitido = request.getAmount().toBigDecimal()
        return this
    }

    fun setPix(
        request: RequestPixImmediate,
        chave: DataRetonroPixQrCode,
        dataReferencia: OffsetDateTime = PixControleData.agora()
    ): Installment {
        val expiracao = dataReferencia.plusSeconds(request.expiration.toLong()).withNano(0)
        applyPixData(chave, PixControleData.formatar(expiracao), dataReferencia)
        valorPixEmitido = request.getAmount().toBigDecimal()
        return this
    }

    private fun applyPixData(
        chave: DataRetonroPixQrCode,
        dueDate: String,
        dataReferencia: OffsetDateTime
    ) {
        U_QrCodePix = chave.data.textContent
        U_pix_textContent = chave.data.textContent
        U_pix_link = chave.data.link
        U_pix_reference = chave.data.reference
        U_pix_consulta_final = "P"
        U_pix_due_date = dueDate
        sanitizarControleConsultaPix(dataReferencia)
    }

    @JsonIgnore
    fun isPixValido(): Boolean {
        if(U_pix_reference.isNullOrEmpty()) {
            return false
        }
        val validade = getPixConsultarAte() ?: return false
        return try {
            !validade.isBefore(PixControleData.agora())
        } catch (ex: Exception) {
            org.slf4j.LoggerFactory.getLogger(Installment::class.java).warn("Validade do PIX da parcela ilegível", ex)
            false
        }
    }

    fun sanitizarControleConsultaPix(dataReferencia: OffsetDateTime = PixControleData.agora()) {
        U_pix_proxima_consulta_em = PixControleData.formatar(dataReferencia.truncatedTo(MINUTES))
        U_pix_consultar_ate = getPixValidadeCalculada()
            ?.let { PixControleData.formatar(it) }
            ?: PixControleData.formatar(dataReferencia.plusDays(1))
    }

    fun podeConsultarPixPagamento(dataReferencia: OffsetDateTime = PixControleData.agora()): Boolean {
        if(U_pix_reference.isNullOrBlank() || U_pix_consulta_final == "M") {
            return false
        }
        val limiteConsulta = getPixConsultarAte()
        if(limiteConsulta != null && dataReferencia.isAfter(limiteConsulta)) {
            return false
        }
        val proximaConsulta = getPixProximaConsultaEm() ?: return true
        return !proximaConsulta.truncatedTo(MINUTES).isAfter(dataReferencia.truncatedTo(MINUTES))
    }

    fun registrarConsultaPix(intervaloMinutos: Long, dataReferencia: OffsetDateTime = PixControleData.agora()) {
        U_pix_proxima_consulta_em = PixControleData.formatar(
            dataReferencia.plusMinutes(intervaloMinutos).truncatedTo(MINUTES)
        )
    }

    //@JsonIgnore: getter sem argumento vira propriedade no JSON. A parcela vai dentro do
    //documento nos PATCH/POST do Service Layer, que rejeita campo que nao e do SAP com -5002.
    @JsonIgnore
    fun getPixProximaConsultaEm(): OffsetDateTime? {
        return parseOffset(U_pix_proxima_consulta_em)
    }

    @JsonIgnore
    fun getPixConsultarAte(): OffsetDateTime? {
        return parseOffset(U_pix_consultar_ate) ?: getPixValidadeCalculada()
    }

    fun calcularJurosSimplesPorDia(taxaDiariaPercent: Double, dataReferencia: LocalDate = PixControleData.hoje(),
                                   valorBase: Double = total): Double {
        if(_dueDate == null) {
            return 0.0
        }
        val diasAtraso = diasAtraso(dataReferencia)
        if(diasAtraso <= 0) {
            return 0.0
        }
        val taxaDiaria = BigDecimal(taxaDiariaPercent)
            .divide(BigDecimal(100), 10, RoundingMode.HALF_UP)
        val juros = BigDecimal(valorBase)
            .multiply(taxaDiaria)
            .multiply(BigDecimal(diasAtraso))
        return juros.setScale(2, RoundingMode.DOWN).toDouble()
    }

    /**
     * Juros de mora usado nos PIX: mesma regra de [RequestPixDueDateBuilder] para escolher a
     * data de referencia. Titulo a vencer usa hoje (juros zero); titulo vencido usa hoje+1,
     * porque o vencimento do QR Code tambem e empurrado para hoje+1.
     */
    fun calcularJurosPix(taxaJurosMoraPercent: Double): Double {
        if(taxaJurosMoraPercent <= 0.0) {
            return 0.0
        }
        val vencimento = dueDate ?: return 0.0
        val vencimentoLocal = LocalDate.parse(vencimento)
        val hoje = PixControleData.hoje()
        val dataReferencia = if(vencimentoLocal.isBefore(hoje)) hoje.plusDays(1) else hoje
        return calcularJurosSimplesPorDia(taxaJurosMoraPercent, dataReferencia, valorACobrar().toDouble())
    }

    /**
     * Validade digital do PIX derivada do [U_pix_due_date]: para data pura usa o fim do
     * dia no fuso do sistema; para datetime (com ou sem offset) converte para OffsetDateTime.
     * Usado como fallback quando [U_pix_consultar_ate] ainda nao foi gravado (registros legados).
     */
    private fun getPixValidadeCalculada(value: String? = U_pix_due_date): OffsetDateTime? {
        if(value.isNullOrBlank()) {
            return null
        }
        return try {
            LocalDate.parse(value, DateTimeFormatter.ISO_LOCAL_DATE)
                .atTime(LocalTime.MAX)
                .atZone(PixControleData.ZONA)
                .toOffsetDateTime()
        } catch (_: Exception) {
            parseOffset(value)
        }
    }

    private fun parseOffset(value: String?): OffsetDateTime? {
        if(value.isNullOrBlank()) {
            return null
        }
        return try {
            OffsetDateTime.parse(value, DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        } catch (_: Exception) {
            try {
                // valores legados sem offset: interpreta no fuso do sistema
                LocalDateTime.parse(value, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                    .atZone(PixControleData.ZONA)
                    .toOffsetDateTime()
            } catch (_: Exception) {
                null
            }
        }
    }

    fun diasAtraso(dataReferencia: LocalDate = PixControleData.hoje()): Long {
        if(_dueDate == null) {
            return 0
        }
        return ChronoUnit.DAYS.between(_dueDate, dataReferencia)
    }

    fun getBy(boleto: Boleto): Boolean {
        if(this.InstallmentId == null)
            return false
        return this.InstallmentId == boleto.numeroDaParcela
    }

    companion object{
        fun reverseExternalIdentifier(id : String) : String{
            return ""
        }
    }

}

class InstallmentRow(
    val _transId : Int,
    val _transRowId : Int,
    val ammount : Double,
    val shortName: String? = null
) : ReconciliationRow{
    @JsonIgnoreProperties
    override fun transNumReconciliation(): Int {
        return _transId
    }

    @JsonIgnoreProperties
    override fun transRowId(): Int {
        return _transRowId
    }

    @JsonIgnoreProperties
    override fun reconcileAmount(): Double {
        return abs(ammount)
    }

    @JsonIgnoreProperties
    override fun shortNameReconciliation(): String? {
        return shortName
    }
}
