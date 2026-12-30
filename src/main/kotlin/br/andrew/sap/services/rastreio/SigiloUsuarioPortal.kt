package br.andrew.sap.services.rastreio

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.authentication.IdentidadePortal
import br.andrew.sap.infrastructure.odata.NextLink
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.sistema.Autorizacao
import br.andrew.sap.services.batch.BatchResponse
import br.andrew.sap.services.comercial.troca.ResultadoTroca
import org.springframework.core.MethodParameter
import org.springframework.data.domain.Page
import org.springframework.data.domain.PageImpl
import org.springframework.http.MediaType
import org.springframework.http.converter.HttpMessageConverter
import org.springframework.http.server.ServerHttpRequest
import org.springframework.http.server.ServerHttpResponse
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice

/**
 * O login gravado em U_portal_criado_por / U_portal_alterado_por (as vezes o CPF) nunca vai para o navegador.
 * Muitos endpoints devolvem o OData cru do SAP (ex.: /pedido-venda/raw/{id}) ou o corpo de um $batch, e por
 * ali o campo passaria inteiro. O resto do rastreio (codigo SAP, e-mail corporativo, data) continua.
 *
 * Cobre o que carrega JSON do SAP sem model: texto, Map/OData, listas, BatchResponse, Page, NextLink, o
 * ResultadoTroca, o Contrato (unico model com os campos) e a Autorizacao (o U_payload guarda quem pediu). Outro model nao tem os
 * campos e passa como esta.
 */
object SigiloUsuarioPortal {
    private val CAMPOS = setOf(CarimboPortal.CRIADO_POR, CarimboPortal.ALTERADO_POR)

    // "U_portal_criado_por": "123" -> "U_portal_criado_por": null
    private val TEXTO = Regex("(\"U_portal_(?:criado|alterado)_por\"\\s*:\\s*)\"(?:[^\"\\\\]|\\\\.)*\"")
    // o mesmo dentro de um texto JSON guardado num campo texto: \"U_portal_criado_por\":\"123\"
    private val ESCAPADO = Regex("(\\\\\"U_portal_(?:criado|alterado)_por\\\\\"\\s*:\\s*)\\\\\"(?:(?!\\\\\").)*\\\\\"")

    fun limparTexto(texto: String): String =
        if (!texto.contains("U_portal_")) texto
        else ESCAPADO.replace(TEXTO.replace(texto, "$1null"), "$1null")

    /** Copia sem o login; devolve o proprio valor quando nao ha o que tirar. */
    fun limpar(valor: Any?, identidade: IdentidadePortalService? = null): Any? = when (valor) {
        null -> null
        is String -> limparTexto(valor)
        is OData -> limparMapa(valor, identidade)?.let { OData(it) } ?: valor
        is Map<*, *> -> limparMapa(valor, identidade) ?: valor
        is Collection<*> -> limparLista(valor, identidade) ?: valor
        is Array<*> -> limparLista(valor.asList(), identidade)?.toTypedArray() ?: valor
        is BatchResponse -> limparBatch(valor)
        is ResultadoTroca -> {
            val respostas = valor.respostas.map(::limparBatch)
            if (respostas == valor.respostas) valor else valor.copy(respostas = respostas)
        }
        is Contrato -> valor.semUsuarioPortal()
        // a venda retida guarda quem pediu no U_payload (CarimboPortal.guardarCriador) para a aprovacao; o
        // registro e lido do SAP a cada pedido, entao limpar a resposta nao muda o que a aprovacao usa
        is Autorizacao -> copiarAutorizacao(valor, identidade)
        is NextLink<*> -> limparLista(valor.content, identidade)?.let { NextLink(it, valor.nextLink) } ?: valor
        is Page<*> -> limparLista(valor.content, identidade)?.let { PageImpl<Any>(it.map { i -> i as Any }, valor.pageable, valor.totalElements) } ?: valor
        else -> valor
    }

    private fun limparBatch(resposta: BatchResponse): BatchResponse {
        val corpo = resposta.body?.let(::limparTexto)
        val mensagem = resposta.errorMessage?.let(::limparTexto)
        return if (corpo == resposta.body && mensagem == resposta.errorMessage) resposta
        else resposta.copy(body = corpo, errorMessage = mensagem)
    }

    private val leitor = JacksonMappers.kotlin()

    private fun copiarAutorizacao(original: Autorizacao, identidade: IdentidadePortalService?): Autorizacao {
        val campos = runCatching { leitor.readValue(original.U_payload, CamposPortal::class.java) }.getOrNull()
        val codigo = IdentidadePortal.lerCodigoSap(campos?.criadoSap)
        val nome = if (campos?.criadoPor == original.U_solicitante && campos?.criadoPor != null)
            runCatching { identidade?.criadorDe(campos)?.nome }.getOrNull() else null
        val seguro = nome?.takeUnless { IdentidadePortal.nomeIdentifica(it, original.U_solicitante) }
            ?: IdentidadePortal.nomeNeutro(codigo.first, codigo.second)
        return Autorizacao(original.U_tipoDocumento, original.U_motivo, original.U_cardCode, limparTexto(original.U_payload)).also {
            it.Code = original.Code; it.Name = original.Name; it.U_cardName = original.U_cardName
            it.U_valor = original.U_valor; it.U_status = original.U_status
            it.U_solicitante = original.U_solicitante?.let { seguro }
            // Approval stores only the login, with no reliable display-name identity to resolve.
            it.U_autorizador = original.U_autorizador?.let { IdentidadePortal.nomeNeutro(null, null) }
            it.U_observacao = original.U_observacao; it.U_docEntryCriado = original.U_docEntryCriado
            it.U_offline_id = original.U_offline_id
        }
    }

    private fun limparMapa(mapa: Map<*, *>, identidade: IdentidadePortalService?): LinkedHashMap<String, Any?>? {
        var mudou = false
        val copia = LinkedHashMap<String, Any?>()
        mapa.forEach { (chave, valor) ->
            if (chave in CAMPOS) { mudou = true; return@forEach }
            val limpo = limpar(valor, identidade)
            if (limpo !== valor) mudou = true
            copia[chave.toString()] = limpo
        }
        return copia.takeIf { mudou }
    }

    private fun limparLista(lista: Collection<*>, identidade: IdentidadePortalService?): List<Any?>? {
        var mudou = false
        val copia = lista.map { item -> limpar(item, identidade).also { if (it !== item) mudou = true } }
        return copia.takeIf { mudou }
    }
}

/** Aplica o [SigiloUsuarioPortal] em toda resposta de controller. */
@RestControllerAdvice
class OcultaUsuarioPortalNaResposta(private val identidade: IdentidadePortalService? = null) : ResponseBodyAdvice<Any> {
    override fun supports(returnType: MethodParameter, converterType: Class<out HttpMessageConverter<*>>): Boolean = true

    override fun beforeBodyWrite(body: Any?, returnType: MethodParameter, selectedContentType: MediaType,
                                 selectedConverterType: Class<out HttpMessageConverter<*>>,
                                 request: ServerHttpRequest, response: ServerHttpResponse): Any? =
        SigiloUsuarioPortal.limpar(body, identidade)
}
