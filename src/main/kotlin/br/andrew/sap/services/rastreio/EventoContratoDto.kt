package br.andrew.sap.services.rastreio

import br.andrew.sap.model.authentication.IdentidadePortal
import br.andrew.sap.model.self.vendafutura.EventoContrato
import br.andrew.sap.model.self.vendafutura.TipoEventoContrato

/**
 * Linha do historico para a tela. [usuario] (o login, as vezes o CPF) so vai para admin; para os outros o nome
 * tambem nunca e o login (ver [IdentidadePortal.nomeIdentifica]).
 */
data class EventoContratoDto(
    val tipo: String?,
    val descricao: String,
    val nome: String?,
    val usuario: String?,
    val email: String?,
    val data: String?,
    val hora: String?,
    val docTipo: String?,
    val docEntry: Int?,
    val docNum: Int?,
    val valor: Double?,
    val freteAntes: Double?,
    val freteDepois: Double?,
    val detalhe: String?,
) {
    companion object {
        fun de(evento: EventoContrato, admin: Boolean) = EventoContratoDto(
            tipo = evento.U_Tipo,
            descricao = TipoEventoContrato.de(evento.U_Tipo)?.descricao ?: evento.U_Tipo.orEmpty(),
            // linha antiga ou gravada sem o cadastro pode ter o login no nome
            nome = if (admin || sistema(evento) || !IdentidadePortal.nomeIdentifica(evento.U_Nome, evento.U_Usuario)) evento.U_Nome
                else IdentidadePortal.nomeNeutro(evento.U_EmpId, evento.U_SlpCode),
            usuario = evento.U_Usuario.takeIf { admin },
            email = evento.U_Email,
            data = evento.U_Data?.take(10),
            hora = evento.U_Hora,
            docTipo = evento.U_DocTipo,
            docEntry = evento.U_DocEntry?.takeIf { it > 0 },
            docNum = evento.U_DocNum?.takeIf { it > 0 },
            valor = evento.U_Valor,
            freteAntes = evento.U_FreteAntes,
            freteDepois = evento.U_FreteDepois,
            // Only details written with verified display names (marker) are exposed to non-admins; without it the
            // detail can contain logins and stays hidden. A CPF/CNPJ that still got through is masked here as a
            // last guard.
            detalhe = when {
                admin -> evento.U_Detalhe?.removePrefix(HistoricoContratoService.DETALHE_LIBERACAO_NOMES_SEGUROS)
                evento.U_Tipo in TIPOS_LIBERACAO -> evento.U_Detalhe
                    ?.takeIf { it.startsWith(HistoricoContratoService.DETALHE_LIBERACAO_NOMES_SEGUROS) }
                    ?.removePrefix(HistoricoContratoService.DETALHE_LIBERACAO_NOMES_SEGUROS)
                    ?.let { semLogin(IdentidadePortal.ocultarDocumentos(it), evento.U_Usuario) }
                // texto livre do admin
                evento.U_Tipo == TipoEventoContrato.CORRECAO_DECIDIDA.name -> evento.U_Detalhe?.let(IdentidadePortal::ocultarDocumentos)
                else -> evento.U_Detalhe
            },
        )

        // o autor das mudancas automaticas ("Sistema"/"sistema") nao e pessoa: o nome contem o login por definicao
        private fun sistema(evento: EventoContrato) = evento.U_Usuario == HistoricoContratoService.SISTEMA.usuario &&
            evento.U_Nome == HistoricoContratoService.SISTEMA.nome

        private val TIPOS_LIBERACAO = setOf(TipoEventoContrato.LIBERACAO_USADA.name,
            TipoEventoContrato.DESCONTO_LIBERADO.name, TipoEventoContrato.LIBERACAO_CANCELADA.name)

        /** O login de quem pediu (gravado no evento) nunca aparece no detalhe para quem nao e admin. */
        private fun semLogin(detalhe: String, login: String?): String {
            val l = login?.trim().orEmpty()
            return if (l.length < 5) detalhe else detalhe.replace(l, IdentidadePortal.OCULTO, ignoreCase = true)
        }
    }
}
