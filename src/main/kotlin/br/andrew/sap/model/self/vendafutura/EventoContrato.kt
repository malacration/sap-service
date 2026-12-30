package br.andrew.sap.model.self.vendafutura

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty

/**
 * Uma linha do historico do contrato de venda futura (@AR_CF_EVENTO, ver RastreioContratoConfiguration e
 * HistoricoContratoService). Master data sem exclusao: so o portal grava, uma linha por acao.
 *
 * Data/Hora no fuso do negocio (venda-futura.zona-negocio). Usuario e o login do portal (pode ser o CPF):
 * a resposta do endpoint so o mostra a admin.
 *
 * O nome vai tambem no getter: so no parametro, o JSON saia com "code"/"u_Contrato" e o SAP recusava toda linha.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
data class EventoContrato(
    @param:JsonProperty("Code") @get:JsonProperty("Code") val Code: String,
    @param:JsonProperty("Name") @get:JsonProperty("Name") val Name: String? = null,
    @param:JsonProperty("U_Contrato") @get:JsonProperty("U_Contrato") val U_Contrato: Int? = null,
    @param:JsonProperty("U_Tipo") @get:JsonProperty("U_Tipo") val U_Tipo: String? = null,
    @param:JsonProperty("U_Nome") @get:JsonProperty("U_Nome") val U_Nome: String? = null,
    @param:JsonProperty("U_Usuario") @get:JsonProperty("U_Usuario") val U_Usuario: String? = null,
    @param:JsonProperty("U_EmpId") @get:JsonProperty("U_EmpId") val U_EmpId: Int? = null,
    @param:JsonProperty("U_SlpCode") @get:JsonProperty("U_SlpCode") val U_SlpCode: Int? = null,
    @param:JsonProperty("U_Email") @get:JsonProperty("U_Email") val U_Email: String? = null,
    @param:JsonProperty("U_Data") @get:JsonProperty("U_Data") val U_Data: String? = null,
    @param:JsonProperty("U_Hora") @get:JsonProperty("U_Hora") val U_Hora: String? = null,
    @param:JsonProperty("U_DocTipo") @get:JsonProperty("U_DocTipo") val U_DocTipo: String? = null,
    @param:JsonProperty("U_DocEntry") @get:JsonProperty("U_DocEntry") val U_DocEntry: Int? = null,
    @param:JsonProperty("U_DocNum") @get:JsonProperty("U_DocNum") val U_DocNum: Int? = null,
    @param:JsonProperty("U_Valor") @get:JsonProperty("U_Valor") val U_Valor: Double? = null,
    @param:JsonProperty("U_FreteAntes") @get:JsonProperty("U_FreteAntes") val U_FreteAntes: Double? = null,
    @param:JsonProperty("U_FreteDepois") @get:JsonProperty("U_FreteDepois") val U_FreteDepois: Double? = null,
    @param:JsonProperty("U_Detalhe") @get:JsonProperty("U_Detalhe") val U_Detalhe: String? = null,
)

/** Acoes registradas no historico do contrato. A descricao e o texto da tela. */
enum class TipoEventoContrato(val descricao: String) {
    CRIADO("Contrato criado"),
    TROCA("Troca de produtos"),
    STATUS_ALTERADO("Situação alterada"),
    CANCELADO("Contrato cancelado"),
    ADIANTAMENTO_EMITIDO("Adiantamento emitido"),
    SALDO_EMITIDO("Adiantamento do saldo emitido"),
    ADIANTAMENTO_VINCULADO("Adiantamento vinculado"),
    ADIANTAMENTO_SUBSTITUIDO("Adiantamento substituído"),
    PIX_BOLETO_REVISAR("Boleto requer revisão após pagamento PIX"),
    PIX_ANTERIOR_CONFERIDO("Referência anterior de PIX conferida"),
    ADIANTAMENTO_DEVOLVIDO("Adiantamento devolvido"),
    RETIRADA_SOLICITADA("Retirada solicitada"),
    NOTA_EMITIDA("Nota de entrega emitida"),
    ENTREGA_DEVOLVIDA("Entrega devolvida"),
    DEVOLUCAO_VINCULADA("Devolução vinculada"),
    CONCILIACAO_CANCELADA("Conciliação cancelada para devolução"),
    RECLASSIFICACAO_ESTORNADA("Reclassificação estornada (nota cancelada)"),
    SOBRA_BAIXADA("Sobra de centavos baixada"),
    APROPRIACAO_DESFEITA("Apropriação desfeita para devolução"),
    APROPRIACAO_REFEITA("Saldo da nota reapropriado"),
    LIBERACAO_USADA("Liberação usada"),
    DESCONTO_LIBERADO("Desconto liberado"),
    LIBERACAO_CANCELADA("Liberação cancelada"),
    CORRECAO_APLICADA("Correção de pendência aplicada"),
    CORRECAO_DECIDIDA("Decisão registrada: contrato volta para as rotinas");

    companion object {
        fun de(codigo: String?): TipoEventoContrato? = entries.firstOrNull { it.name == codigo }
    }
}

/** Documento ligado ao evento. [tipo] e a tabela do SAP: ODPI, OINV, ORIN, OQUT, ORDR, OJDT. */
data class DocumentoEvento(val tipo: String, val docEntry: Int?, val docNum: Int? = null)
