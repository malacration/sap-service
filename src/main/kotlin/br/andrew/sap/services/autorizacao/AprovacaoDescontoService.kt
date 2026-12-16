package br.andrew.sap.services.autorizacao

import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sistema.Autorizacao
import br.andrew.sap.services.pricing.LiberacaoDescontoService
import br.andrew.sap.services.pricing.LimiteDescontoService
import org.springframework.stereotype.Service

/**
 * Venda retida por DESCONTO_ACIMA_COMISSAO e aprovada: grava o @LIB_DESCONTO (quem aprovou, quem
 * pediu, item, teto da comissao no momento e desconto) ANTES de reenviar o documento, e o documento
 * sai com U_lib_desconto apontando para o registro - e o que a TN de venda aceita como liberacao.
 * Outros motivos passam direto.
 */
@Service
class AprovacaoDescontoService(
    private val limiteDesconto: LimiteDescontoService,
    private val registro: LiberacaoDescontoService,
) {
    fun <T : Document> preparar(autorizacao: Autorizacao, documento: T, tipoDoc: String, aprovador: String): T {
        if (autorizacao.U_motivo != DescontoAcimaComissaoRegra.MOTIVO) return documento
        val acima = limiteDesconto.avaliarDocumento(documento).filter { it.acimaDoLimite }
        val solicitante = autorizacao.U_solicitante ?: ""
        val liberacao = registro.registrar(registro.montar(
            regra = DescontoAcimaComissaoRegra.MOTIVO,
            tipoDoc = tipoDoc,
            docEntry = null,
            cardCode = documento.CardCode,
            filial = documento.getBPL_IDAssignedToInvoice(),
            liberadoPor = LiberacaoDescontoService.Pessoa(aprovador, aprovador),
            solicitante = LiberacaoDescontoService.Pessoa(solicitante, solicitante),
            itens = acima,
            autorizacao = autorizacao.Code,
        ))
        documento.U_lib_desconto = liberacao.Code
        return documento
    }
}
