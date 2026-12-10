package br.andrew.sap.services.relatorio

import br.andrew.sap.model.relatorio.CampoCatalogo
import br.andrew.sap.model.relatorio.CatalogoRelatorio
import br.andrew.sap.model.relatorio.TipoCampo
import org.springframework.stereotype.Component

/** Colunas configuraveis da necessidade de producao; o produto fica fixo e nao entra aqui. Ids = propriedades do JSON da linha. */
@Component
class NecessidadeProducaoCatalogo : CatalogoRelatorio {
    override val id = "necessidade-producao"
    override val campos = listOf(
        CampoCatalogo("grupo", "Grupo", TipoCampo.TEXTO),
        CampoCatalogo("estoque", "Estoque", TipoCampo.QUANTIDADE),
        CampoCatalogo("pedido", "Pedido", TipoCampo.QUANTIDADE, "PEDIDO"),
        CampoCatalogo("contratoVendaFutura", "Contrato", TipoCampo.QUANTIDADE, "CONTRATO"),
        CampoCatalogo("semPrevisao", "Sem previsão", TipoCampo.QUANTIDADE, "SEM_PREVISAO"),
        CampoCatalogo("emProducao", "Em produção", TipoCampo.QUANTIDADE, "EM_PRODUCAO"),
        CampoCatalogo("emCarregamento", "Em carregamento", TipoCampo.QUANTIDADE, "EM_CARREGAMENTO"),
    )
}
