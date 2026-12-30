package br.andrew.sap.services.comercial

import org.springframework.stereotype.Service

/** Previa de uma acao do contrato. A que passa um pouco da hora nao grava nada errado: a acao confere tudo de novo sob a trava. */
abstract class PreviaNoPrazo<T>(private val oQue: String, private val consultar: (Int) -> T) : ConsultaNoPrazo() {
    fun previa(id: Int, autorizar: () -> Unit): T = ler("Previa de $oQue do contrato $id", id, autorizar) { consultar(id) }
}

@Service
class PreviaEncerramentoNoPrazo(encerramento: EncerramentoContratoService) :
    PreviaNoPrazo<PreviaEncerramento>("encerramento", { encerramento.previa(it) })

@Service
class PreviaEmissaoNoPrazo(emissao: EmissaoAdiantamentoVendaFuturaService) :
    PreviaNoPrazo<PreviaEmissaoAdiantamento>("emissao dos adiantamentos", { emissao.previa(it) })
