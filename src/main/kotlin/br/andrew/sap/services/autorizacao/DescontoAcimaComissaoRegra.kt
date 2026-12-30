package br.andrew.sap.services.autorizacao

import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.services.pricing.LimiteDescontoService
import br.andrew.sap.services.pricing.ModoLimiteDesconto
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

/**
 * Venda (pedido/cotacao, online, offline e reenvio) com desconto do vendedor acima do teto da
 * comissao da tabela de preco vai para a fila de autorizacao (decisao 1 (c) do plano). Quem aprova
 * se cadastra em Autorizadores; a aprovacao grava o @LIB_DESCONTO e reenvia com U_lib_desconto.
 *
 * desconto.limite.modo=log (padrao): so registra em log o que seria retido e deixa passar, para
 * comparar com a base da Forca antes de ligar o bloqueio. Como toda regra do motor, so vale na
 * filial em que estiver ativa em Regras por Filial.
 *
 * Falha ao ler comissao/condicao: em log deixa passar (com erro no log); em bloqueio retem
 * (falha fechada - o aprovador ve o documento).
 */
@Component
class DescontoAcimaComissaoRegra(private val limiteDesconto: LimiteDescontoService) : RegraAutorizacao {

    private val log = LoggerFactory.getLogger(DescontoAcimaComissaoRegra::class.java)

    override val motivo = MOTIVO

    override fun avalia(documento: Document): Boolean {
        val bloqueia = limiteDesconto.modo == ModoLimiteDesconto.BLOQUEIO
        val acima = try {
            limiteDesconto.acimaDoLimite(documento)
        } catch (e: Exception) {
            log.error("Falha ao conferir o limite de desconto da venda de ${documento.CardCode}: ${e.message}", e)
            return bloqueia
        }
        return bloqueia && acima.isNotEmpty()
    }

    companion object {
        const val MOTIVO = "DESCONTO_ACIMA_COMISSAO"
    }
}
