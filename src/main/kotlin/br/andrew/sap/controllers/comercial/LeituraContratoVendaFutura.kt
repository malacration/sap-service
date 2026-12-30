package br.andrew.sap.controllers.comercial

import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.security.acesso.AcessoLeituraDocumentoVenda
import com.github.benmanes.caffeine.cache.Caffeine
import org.springframework.http.HttpStatus
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.web.client.HttpClientErrorException
import java.time.Duration

/** Conferencia de toda leitura de um contrato ([AcessoLeituraDocumentoVenda]). As acoes seguem o [AcessoContratoVendaFutura]. */
@Service
class LeituraContratoVendaFutura(private val contratos: ContratoVendaFuturaService) {
    class Responsavel(val vendedor: Int, val filial: Int)

    /** A tela abre com varias leituras juntas: uma consulta so ao SAP responde por todas. */
    private val responsaveis = Caffeine.newBuilder().expireAfterWrite(Duration.ofMinutes(1)).maximumSize(1000).build<Int, Responsavel>()

    /** A cobranca nao tem regra propria: quem trabalha nela recebe o vendedor_viewer das filiais dele (decisao do usuario de 2026-12-28). */
    fun exigir(id: Int, auth: Authentication) {
        val usuario = auth as? User ?: throw negado()
        if (usuario.isAdmin()) return
        val contrato = responsavel(id)
        if (!AcessoLeituraDocumentoVenda.pode(usuario, contrato.vendedor, contrato.filial)) throw negado()
    }

    fun responsavel(id: Int): Responsavel = responsaveis.get(id) {
        try { contratos.getById(id).tryGetValue<Contrato>().let { Responsavel(it.U_vendedor, it.U_filial) } }
        catch (e: HttpClientErrorException.NotFound) {
            throw AcessoContratoNegadoException("O contrato $id não foi encontrado.", HttpStatus.NOT_FOUND)
        }
    }

    private fun negado() = AcessoContratoNegadoException("Você não tem permissão para ver este contrato.")
}
