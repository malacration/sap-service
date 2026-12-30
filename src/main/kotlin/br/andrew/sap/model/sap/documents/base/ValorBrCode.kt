package br.andrew.sap.model.sap.documents.base

import java.math.BigDecimal

/** Valor escrito no "copia e cola" do PIX (BR Code: campos de identificador, tamanho e conteudo; o 54 e o valor). */
object ValorBrCode {
    private const val VALOR = "54"

    /** Nulo = o codigo nao traz o valor ou nao da para ler; nunca quer dizer zero. */
    fun ler(copiaECola: String?): BigDecimal? {
        val codigo = copiaECola?.trim().orEmpty()
        var i = 0
        while (i + 4 <= codigo.length) {
            val tamanho = codigo.substring(i + 2, i + 4).takeIf { t -> t.all { it in '0'..'9' } }?.toInt() ?: return null
            val fim = i + 4 + tamanho
            if (fim > codigo.length) return null
            if (codigo.startsWith(VALOR, i)) return codigo.substring(i + 4, fim).toBigDecimalOrNull()?.takeIf { it.signum() > 0 }
            i = fim
        }
        return null
    }
}
