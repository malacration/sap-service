package br.andrew.sap.services.batch

import br.andrew.sap.infrastructure.json.JacksonMappers
import org.slf4j.LoggerFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

data class BatchResponse(
    val statusCode: Int,
    val body: String?,
    val success: Boolean,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val contentId: Int? = null
) {
    /** [body] mantém a parte MIME original. O JSON começa após seus cabeçalhos. */
    private val json: JsonNode? by lazy {
        if (!success || statusCode == 204 || statusCode == 205 || body.isNullOrBlank()) return@lazy null
        val inicio = body.indexOf('{')
        if (inicio < 0) {
            avisarFalhaLeitura("objeto JSON ausente")
            return@lazy null
        }
        try {
            mapper.readTree(body.substring(inicio))
        } catch (e: Exception) {
            avisarFalhaLeitura(e.javaClass.simpleName)
            null
        }
    }

    internal fun corpoJson(): JsonNode? = json

    internal fun <T : Any> lerJson(leitor: ObjectMapper, tipo: Class<T>): T? {
        val objeto = corpoJson() ?: return null
        return try {
            leitor.treeToValue(objeto, tipo)
        } catch (e: Exception) {
            avisarFalhaLeitura(e.javaClass.simpleName)
            null
        }
    }

    private fun avisarFalhaLeitura(motivo: String) {
        logger.warn("Não foi possível ler a resposta de sucesso do batch (HTTP {}, Content-ID {}): {}",
            statusCode, contentId, motivo)
    }

    private companion object {
        val mapper = JacksonMappers.plain()
        val logger = LoggerFactory.getLogger(BatchResponse::class.java)
    }
}
