package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.model.authentication.User
import br.andrew.sap.services.comercial.devolucao.v2.PlanoApropriacao
import org.springframework.stereotype.Service

/**
 * Consultas da lista, da abertura e das previas do contrato. A leitura que atrasou e jogada fora se o contrato foi gravado depois que ela
 * comecou: depois de uma retirada a tela le de novo, e a leitura de antes mostraria o contrato como era.
 */
@Service
class LeiturasContratoNoPrazo(private val trava: TravaContratoVendaFutura) : ConsultaNoPrazo() {

    /**
     * [pedido] e tudo, alem do contrato, de que a resposta depende (corpo, parametros, usuario): repetir com outro pedido nao pode
     * receber a leitura deste. [autorizar] roda em toda consulta, dentro do mesmo prazo.
     */
    fun <T> contrato(rota: String, id: Int, pedido: Any? = null, autorizar: (() -> Unit)? = null, consultar: () -> T): T =
        ler("$rota do contrato $id", listOf(rota, id, pedido?.let { PlanoApropriacao.hash(mapper.writeValueAsString(it)) }), autorizar,
            { trava.alteradoNosUltimos(id, it) }, consultar)

    /** O resultado depende de quem pede: a chave leva o usuario com o recorte dele. */
    fun <T> lista(usuario: User, pedido: List<Any?>, consultar: () -> T): T = ler("Lista de contratos",
        listOf("lista", recorte(usuario), pedido),
        mudou = { trava.alteradoNosUltimos(TravaContratoVendaFutura.QUALQUER_CONTRATO, it) }, consultar = consultar)

    companion object {
        private val mapper = JacksonMappers.kotlin()

        /** O que muda na resposta conforme quem pede. */
        fun recorte(usuario: User): List<Any?> =
            listOf(usuario.id, usuario.origin, usuario.salesPersonCode, usuario.bussinesPlace, usuario.filiaisColaborador, usuario.roles)
    }
}
