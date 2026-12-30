package br.andrew.sap.services.rastreio

import br.andrew.sap.model.self.vendafutura.EventoContrato
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeast
import org.mockito.kotlin.mock
import org.mockito.kotlin.mockingDetails
import org.mockito.kotlin.verify

/** Historico real com o SAP falso e a gravacao na mesma thread: o teste le as linhas que iriam para o @AR_CF_EVENTO. */
class HistoricoDeTeste {
    val eventos = mock<EventoContratoService>()
    val service = HistoricoContratoService(eventos).also { it.executor = java.util.concurrent.Executor { r -> r.run() } }

    fun linhas(): List<EventoContrato> {
        if (mockingDetails(eventos).invocations.none { it.method.name == "save" }) return listOf()
        val captor = argumentCaptor<EventoContrato>()
        verify(eventos, atLeast(1)).save(captor.capture())
        return captor.allValues
    }

    fun tipos(): List<String?> = linhas().map { it.U_Tipo }
}
