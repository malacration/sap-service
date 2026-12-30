package br.andrew.sap.services.autorizacao

import br.andrew.sap.model.sistema.Autorizacao
import br.andrew.sap.services.comercial.ConsultaNoPrazo
import br.andrew.sap.services.comercial.correcao.Leitura
import org.springframework.stereotype.Service
import java.time.Duration

/** A fila de quem aprova e o historico, com hora para responder: num pico do SAP a tela recebe EM_ANDAMENTO e consulta de novo. */
@Service
class AutorizacoesPendentes(
    private val autorizacoes: AutorizacaoService,
    private val autorizadores: AutorizadorService,
) : ConsultaNoPrazo() {
    @Volatile private var decididaEm = System.nanoTime()

    fun de(usuario: String): List<Autorizacao> = ler("Lista de autorizacoes pendentes", usuario,
        mudou = ::decididaDepois) {
        val motivos = Leitura { autorizadores.motivosDe(usuario) }
        val pendentes = autorizacoes.getPendentes()
        motivos.ler().let { meus -> pendentes.filter { it.U_motivo in meus } }
    }

    /** Todas, igual para qualquer usuario. */
    fun historico(): List<Autorizacao> = ler("Historico de autorizacoes", Historico, mudou = ::decididaDepois) { autorizacoes.getTodas() }

    private data object Historico
    private fun decididaDepois(desde: Duration) = System.nanoTime() - decididaEm <= desde.toNanos()

    /** Uma decisao foi tomada (ou parou no meio): a leitura que comecou antes ainda a mostraria na fila. */
    fun decidida() { decididaEm = System.nanoTime() }
}
