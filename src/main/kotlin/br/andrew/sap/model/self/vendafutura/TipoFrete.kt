package br.andrew.sap.model.self.vendafutura

/**
 * Entrega ou retirada do contrato, gravado em U_tipoFrete a partir do Incoterms do pedido de origem
 * (RDR12.Incoterms, NVARCHAR).
 *
 * Regra unica, a mesma da Q4 do diagnostico (diagnostico-vf-q4-incoterms-x-frete.sql), sempre como
 * texto depois do trim:
 *  - "9" = RETIRADA ("Sem Frete");
 *  - um digito de "0" a "8" = ENTREGA;
 *  - vazio ou qualquer outro valor = INDEFINIDO. A base tem lixo antigo ("9d", "9,", "O", "00",
 *    "01", "99"): nao da para saber o que o usuario quis, entao nao vira entrega nem retirada.
 *
 * INDEFINIDO: a troca recusa o contrato ate ele ser classificado, e o aviso de Incoterms x frete
 * pede a correcao.
 */
enum class TipoFrete {
    ENTREGA,
    RETIRADA,
    INDEFINIDO;

    companion object {
        const val INCOTERMS_RETIRADA = 9
        private val ENTREGA_CODIGOS = ('0'..'8').map { it.toString() }.toSet()

        fun doIncoterms(incoterms: Int?): TipoFrete = doIncoterms(incoterms?.toString())

        fun doIncoterms(incoterms: String?): TipoFrete = when (incoterms?.trim()) {
            INCOTERMS_RETIRADA.toString() -> RETIRADA
            in ENTREGA_CODIGOS -> ENTREGA
            else -> INDEFINIDO
        }

        fun from(valor: String?): TipoFrete? = entries.firstOrNull { it.name == valor?.trim()?.uppercase() }
    }
}
