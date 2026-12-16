package br.andrew.sap.model.self.vendafutura

/**
 * Entrega ou retirada do contrato, gravado em U_tipoFrete a partir do Incoterms do pedido de origem
 * (RDR12.Incoterms: 9 = retirada / "Sem Frete"; qualquer outro valor = entrega).
 *
 * INDEFINIDO = pedido de origem sem Incoterms. A troca recusa esse contrato ate ele ser classificado.
 */
enum class TipoFrete {
    ENTREGA,
    RETIRADA,
    INDEFINIDO;

    companion object {
        const val INCOTERMS_RETIRADA = 9

        fun doIncoterms(incoterms: Int?): TipoFrete = when (incoterms) {
            null -> INDEFINIDO
            INCOTERMS_RETIRADA -> RETIRADA
            else -> ENTREGA
        }

        fun from(valor: String?): TipoFrete? = entries.firstOrNull { it.name == valor?.trim()?.uppercase() }
    }
}
