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
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
data class EventoContrato(
    @JsonProperty("Code") val Code: String,
    @JsonProperty("Name") val Name: String? = null,
    @JsonProperty("U_Contrato") val U_Contrato: Int? = null,
    @JsonProperty("U_Tipo") val U_Tipo: String? = null,
    @JsonProperty("U_Nome") val U_Nome: String? = null,
    @JsonProperty("U_Usuario") val U_Usuario: String? = null,
    @JsonProperty("U_EmpId") val U_EmpId: Int? = null,
    @JsonProperty("U_SlpCode") val U_SlpCode: Int? = null,
    @JsonProperty("U_Email") val U_Email: String? = null,
    @JsonProperty("U_Data") val U_Data: String? = null,
    @JsonProperty("U_Hora") val U_Hora: String? = null,
    @JsonProperty("U_DocTipo") val U_DocTipo: String? = null,
    @JsonProperty("U_DocEntry") val U_DocEntry: Int? = null,
    @JsonProperty("U_DocNum") val U_DocNum: Int? = null,
    @JsonProperty("U_Valor") val U_Valor: Double? = null,
    @JsonProperty("U_FreteAntes") val U_FreteAntes: Double? = null,
    @JsonProperty("U_FreteDepois") val U_FreteDepois: Double? = null,
    @JsonProperty("U_Detalhe") val U_Detalhe: String? = null,
)

/** Acoes registradas no historico do contrato. A descricao e o texto da tela. */
enum class TipoEventoContrato(val descricao: String) {
    CRIADO("Contrato criado"),
    TROCA("Troca de produtos"),
    STATUS_ALTERADO("Situacao alterada"),
    CANCELADO("Contrato cancelado"),
    ADIANTAMENTO_EMITIDO("Adiantamento emitido"),
    SALDO_EMITIDO("Adiantamento do saldo emitido"),
    ADIANTAMENTO_VINCULADO("Adiantamento vinculado"),
    ADIANTAMENTO_SUBSTITUIDO("Adiantamento substituido"),
    ADIANTAMENTO_DEVOLVIDO("Adiantamento devolvido"),
    RETIRADA_SOLICITADA("Retirada solicitada"),
    NOTA_EMITIDA("Nota de entrega emitida"),
    ENTREGA_DEVOLVIDA("Entrega devolvida"),
    DEVOLUCAO_VINCULADA("Devolucao vinculada"),
    CONCILIACAO_CANCELADA("Conciliacao cancelada para devolucao"),
    RECLASSIFICACAO_ESTORNADA("Reclassificacao estornada (nota cancelada)"),
    SOBRA_BAIXADA("Sobra de centavos baixada"),
    APROPRIACAO_DESFEITA("Apropriacao desfeita para devolucao"),
    APROPRIACAO_REFEITA("Saldo da nota reapropriado"),
    LIBERACAO_USADA("Liberacao usada"),
    DESCONTO_LIBERADO("Desconto liberado"),
    LIBERACAO_CANCELADA("Liberacao cancelada");

    companion object {
        fun de(codigo: String?): TipoEventoContrato? = entries.firstOrNull { it.name == codigo }
    }
}

/** Documento ligado ao evento. [tipo] e a tabela do SAP: ODPI, OINV, ORIN, OQUT, ORDR, OJDT. */
data class DocumentoEvento(val tipo: String, val docEntry: Int?, val docNum: Int? = null)
