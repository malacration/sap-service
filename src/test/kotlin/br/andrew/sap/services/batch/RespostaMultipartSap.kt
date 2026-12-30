package br.andrew.sap.services.batch

/** Formato do Service Layer. Cada parte MIME carrega cabeçalhos HTTP antes do JSON. */
internal fun respostaMultipartSap(vararg partes: Pair<Int, String?>): List<BatchResponse> {
    val changeset = partes.all { it.first in 200..299 }
    val resposta = buildList {
        if (changeset) {
            add("--batchresponse_teste")
            add("Content-Type: multipart/mixed; boundary=changesetresponse_teste")
            add("")
        }
        partes.forEachIndexed { i, (status, corpo) ->
            add(if (changeset) "--changesetresponse_teste" else "--batchresponse_teste")
            add("Content-Type: application/http")
            add("Content-Transfer-Encoding: binary")
            add("Content-ID: ${i + 1}")
            add("")
            val motivo = when (status) {
                201 -> "Created"
                204 -> "No Content"
                400 -> "Bad Request"
                else -> "OK"
            }
            add("HTTP/1.1 $status $motivo")
            add("OData-Version: 4.0")
            if (corpo != null) {
                add("Content-Type: application/json;charset=utf-8")
                add("Content-Length: ${corpo.toByteArray(Charsets.UTF_8).size}")
            }
            add("")
            if (corpo != null) add(corpo)
        }
        if (changeset) add("--changesetresponse_teste--")
        add("--batchresponse_teste--")
    }.joinToString("\r\n")
    return BatchRespondeHandler().parseBatchResponse(resposta)
}
