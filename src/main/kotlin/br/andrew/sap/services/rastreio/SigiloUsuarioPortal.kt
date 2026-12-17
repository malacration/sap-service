package br.andrew.sap.services.rastreio

import br.andrew.sap.infrastructure.odata.NextLink
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.sistema.Autorizacao
import br.andrew.sap.services.batch.BatchResponse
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
 * Contrato (unico model com os campos) e a Autorizacao (o U_payload guarda quem pediu). Outro model nao tem os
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
    fun limpar(valor: Any?): Any? = when (valor) {
        null -> null
        is String -> limparTexto(valor)
        is OData -> limparMapa(valor)?.let { OData(it) } ?: valor
        is Map<*, *> -> limparMapa(valor) ?: valor
        is Collection<*> -> limparLista(valor) ?: valor
        is Array<*> -> limparLista(valor.asList())?.toTypedArray() ?: valor
        is BatchResponse -> valor.body?.let { limparTexto(it) }?.takeIf { it != valor.body }?.let { valor.copy(body = it) } ?: valor
        is Contrato -> valor.semUsuarioPortal()
        // a venda retida guarda quem pediu no U_payload (CarimboPortal.guardarCriador) para a aprovacao; o
        // registro e lido do SAP a cada pedido, entao limpar a resposta nao muda o que a aprovacao usa
        is Autorizacao -> valor.also { it.U_payload = limparTexto(it.U_payload) }
        is NextLink<*> -> limparLista(valor.content)?.let { NextLink(it, valor.nextLink) } ?: valor
        is Page<*> -> limparLista(valor.content)?.let { PageImpl<Any>(it.map { i -> i as Any }, valor.pageable, valor.totalElements) } ?: valor
        else -> valor
    }

    private fun limparMapa(mapa: Map<*, *>): LinkedHashMap<String, Any?>? {
        var mudou = false
        val copia = LinkedHashMap<String, Any?>()
        mapa.forEach { (chave, valor) ->
            if (chave in CAMPOS) { mudou = true; return@forEach }
            val limpo = limpar(valor)
            if (limpo !== valor) mudou = true
            copia[chave.toString()] = limpo
        }
        return copia.takeIf { mudou }
    }

    private fun limparLista(lista: Collection<*>): List<Any?>? {
        var mudou = false
        val copia = lista.map { item -> limpar(item).also { if (it !== item) mudou = true } }
        return copia.takeIf { mudou }
    }
}

/** Aplica o [SigiloUsuarioPortal] em toda resposta de controller. */
@RestControllerAdvice
class OcultaUsuarioPortalNaResposta : ResponseBodyAdvice<Any> {
    override fun supports(returnType: MethodParameter, converterType: Class<out HttpMessageConverter<*>>): Boolean = true

    override fun beforeBodyWrite(body: Any?, returnType: MethodParameter, selectedContentType: MediaType,
                                 selectedConverterType: Class<out HttpMessageConverter<*>>,
                                 request: ServerHttpRequest, response: ServerHttpResponse): Any? =
        SigiloUsuarioPortal.limpar(body)
}
