package br.andrew.sap.security

import br.andrew.sap.infrastructure.security.RoleBasedAuthorizationFilter
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.services.security.RegrasArquivoService
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.core.io.DefaultResourceLoader

/** Quem tem so vf_adiantamento ou so vf_devolucao_entrega abre o contrato inteiro, e nada alem dele. */
class PapeisVendaFuturaSozinhosRulesTest {

    private val autorizacao = RoleBasedAuthorizationFilter(RegrasArquivoService(DefaultResourceLoader()), "")
    private val papeis = listOf("vf_adiantamento", "vf_devolucao_entrega")

    private fun pode(papel: String, metodo: String, caminho: String) = autorizacao.isAuthorized(caminho, metodo,
        User("60", "Fulano", UserOriginEnum.EmployeesInfo, "fulano", "", "", listOf(4), listOf(papel)))

    @Test
    fun `cada papel sozinho le tudo o que a tela do contrato consulta`() = papeis.forEach { papel ->
        listOf("/me", "/branch", "/contrato-venda-futura", "/contrato-venda-futura/658", "/contrato-venda-futura/658/produtos",
            "/contrato-venda-futura/658/saldo", "/contrato-venda-futura/658/negociacao", "/contrato-venda-futura/entregas/658",
            "/future-sales/pedidos/658", "/down-payment/contrato-venda-futura/658", "/business-partners/CLI9999902",
            "/contrato-venda-futura/658/adiantamentos/10/parcelas/1/boleto", "/invoice/5/boletos", "/invoice/5/parcela/1",
        ).forEach { assertTrue(pode(papel, "get", it), "$papel GET $it") }
        listOf("/business-partners/search", "/contrato-venda-futura/nextlink").forEach { assertTrue(pode(papel, "post", it), "$papel POST $it") }
    }

    @Test
    fun `a leitura do cliente nao abre as outras consultas de parceiro nem gravacao`() = papeis.forEach { papel ->
        listOf("/business-partners", "/business-partners/contas-receber", "/business-partners/search-vendedor", "/business-partners/search-fornecedor",
            "/business-partners/cientes", "/business-partners/cpf-cnpj", "/business-partners/pedido-venda-parceiro", "/business-partners/FOR9999901",
            "/business-partners/key/CLI9999902/create", "/future-sales/658/saida",
        ).forEach { assertFalse(pode(papel, "get", it), "$papel GET $it") }
        listOf("/business-partners/CLI9999902", "/business-partners", "/business-partners/save", "/business-partners/novo",
            "/business-partners/contas-receber/nextlink", "/down-payment/contrato-venda-futura/658",
            "/down-payment/contrato-venda-futura/658/pix", "/future-sales/pedidos/658", "/contrato-venda-futura/pedido-retirada",
        ).forEach { assertFalse(pode(papel, "post", it), "$papel POST $it") }
    }

    @Test
    fun `um papel nao ganha a acao do outro`() {
        assertFalse(pode("vf_devolucao_entrega", "post", "/contrato-venda-futura/658/adiantamentos/vincular"))
        assertFalse(pode("vf_devolucao_entrega", "post", "/contrato-venda-futura/658/emissao-adiantamentos"))
        assertFalse(pode("vf_adiantamento", "post", "/contrato-venda-futura/658/entregas/270040/devolucoes"))
    }

    @Test
    fun `vendedor_viewer consulta o contrato e imprime a cobranca, sem nenhuma acao`() {
        val papel = "vendedor_viewer"
        listOf("/me", "/branch", "/contrato-venda-futura", "/contrato-venda-futura/658", "/contrato-venda-futura/658/produtos", "/contrato-venda-futura/658/saldo",
            "/contrato-venda-futura/658/historico", "/contrato-venda-futura/658/negociacao", "/contrato-venda-futura/entregas/658", "/future-sales/pedidos/658",
            "/down-payment/contrato-venda-futura/658", "/contrato-venda-futura/658/adiantamentos/10/parcelas/1/boleto", "/invoice/5/boletos", "/invoice/5/parcela/1",
        ).forEach { assertTrue(pode(papel, "get", it), it) }
        // rotas antigas que gravam por GET, emissao, PIX e as outras notas
        listOf("/contrato-venda-futura/encerrar/658", "/contrato-venda-futura/devolver/5", "/contrato-venda-futura/emitir-boletos/658", "/contrato-venda-futura/pendentes-baixa/658",
            "/contrato-venda-futura/658/encerramento/previa", "/invoice", "/invoice/5", "/invoice/5/create-pix", "/invoice/cardcode/C1/payment",
        ).forEach { assertFalse(pode(papel, "get", it), it) }
        listOf("/contrato-venda-futura/pedido-retirada", "/contrato-venda-futura/troca", "/contrato-venda-futura/658/encerrar", "/contrato-venda-futura/658/emissao-adiantamentos",
            "/contrato-venda-futura/658/liberacao", "/down-payment/contrato-venda-futura/658/pix", "/contrato-venda-futura/658/entregas/5/devolucoes",
        ).forEach { assertFalse(pode(papel, "post", it), it) }
        assertFalse(pode(papel, "put", "/contrato-venda-futura/658/localidade"))
    }

    @Test
    fun `cobranca sozinha nao abre contrato, e com viewer e pix consulta, imprime e gera PIX, sem outra acao`() {
        val equipe = User("60", "Fulano", UserOriginEnum.EmployeesInfo, "fulano", "", "", listOf(4), listOf("cobranca", "vendedor_viewer", "pix"))
        listOf("/contrato-venda-futura", "/contrato-venda-futura/658", "/future-sales/pedidos/658", "/down-payment/contrato-venda-futura/658",
            "/contrato-venda-futura/658/adiantamentos/10/parcelas/1/boleto").forEach {
            assertFalse(pode("cobranca", "get", it), it)
            assertTrue(autorizacao.isAuthorized(it, "get", equipe), it)
        }
        assertTrue(autorizacao.isAuthorized("/down-payment/contrato-venda-futura/658/pix", "post", equipe))
        listOf("/contrato-venda-futura/encerrar/658", "/contrato-venda-futura/devolver/5", "/contrato-venda-futura/emitir-boletos/658")
            .forEach { assertFalse(autorizacao.isAuthorized(it, "get", equipe), it) }
        listOf("/contrato-venda-futura/658/encerrar", "/contrato-venda-futura/troca", "/contrato-venda-futura/pedido-retirada")
            .forEach { assertFalse(autorizacao.isAuthorized(it, "post", equipe), it) }
    }

    @Test
    fun `atualizacao_cadastral so gera o link`() {
        assertTrue(pode("atualizacao_cadastral", "post", "/business-partners/key/CLI0001/create"))
        listOf("/business-partners/key/CLI0001/create", "/business-partners/CLI0001", "/contrato-venda-futura").forEach { assertFalse(pode("atualizacao_cadastral", "get", it), it) }
        listOf("vendedor", "cobranca").forEach { assertFalse(pode(it, "post", "/business-partners/key/CLI0001/create"), it) }
    }
}
