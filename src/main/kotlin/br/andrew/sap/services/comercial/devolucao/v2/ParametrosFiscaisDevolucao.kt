package br.andrew.sap.services.comercial.devolucao.v2

import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.DocumentLines
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component

interface ParametrosFiscaisDevolucao {
    fun resolver(nota: Invoice, linhas: List<DocumentLines>): ParametrosFiscais
}

@Component
class ParametrosFiscaisDevolucaoPendente(
    @Value("\${venda-futura.devolucao.fiscal-validado:false}") private val fiscalValidado: Boolean,
) : ParametrosFiscaisDevolucao {
    override fun resolver(nota: Invoice, linhas: List<DocumentLines>): ParametrosFiscais {
        // A flag alone cannot supply the fiscal parameters. Keep the stub fail-closed until replaced.
        val mensagem = if (fiscalValidado) "Os parâmetros fiscais ainda não foram implementados."
        else "Os parâmetros fiscais da devolução ainda não foram validados."
        return ParametrosFiscais("PENDENTE", bloqueios = listOf(Bloqueio("FISCAL_PENDENTE", mensagem)))
    }
}
