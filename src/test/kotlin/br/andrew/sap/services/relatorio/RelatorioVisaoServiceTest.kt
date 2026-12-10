package br.andrew.sap.services.relatorio

import br.andrew.sap.model.relatorio.ColunaCalculada
import br.andrew.sap.model.relatorio.ColunaLayout
import br.andrew.sap.model.relatorio.LayoutVisao
import br.andrew.sap.model.relatorio.RelatorioVisao
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.springframework.http.HttpStatus

class RelatorioVisaoServiceTest {
    private val mapper = jacksonObjectMapper()
    private val relatorio = "necessidade-producao"
    private val dono = "EmployeesInfo:7"
    private val code = RelatorioVisaoService.code(relatorio, dono)
    private val ids = NecessidadeProducaoCatalogo().campos.map { it.id }

    private fun service(repo: RelatorioVisaoRepositorio, ativo: Boolean = true) =
        RelatorioVisaoService(repo, listOf(NecessidadeProducaoCatalogo()), mapper, ativo)

    private fun salvo(json: String) = mock<RelatorioVisaoRepositorio> {
        on { buscar(code) } doReturn RelatorioVisao(Code = code, U_Versao = 3, U_Config = json)
    }

    @Test
    fun `sem visao salva devolve o catalogo todo visivel na ordem do catalogo`() {
        val resposta = service(mock()).obter(relatorio, dono)

        assertFalse(resposta.salvo)
        assertEquals(ids, resposta.layout.colunas.map { it.id })
        assertTrue(resposta.layout.colunas.all { it.visivel && it.cor == null })
        assertEquals("necessidade-producao", resposta.catalogo.id)
        assertEquals("Sem previsão", resposta.catalogo.campos.first { it.id == "semPrevisao" }.rotulo)
    }

    @Test
    fun `leitura descarta coluna que saiu do catalogo e acrescenta visivel a que entrou`() {
        val json = """{"v":1,"colunas":[{"id":"pedido","visivel":false,"cor":"#112233"},{"id":"antiga","visivel":true},
            {"id":"estoque","visivel":true},{"id":"pedido","visivel":true}],"calculadas":[]}"""

        val resposta = service(salvo(json)).obter(relatorio, dono)

        assertTrue(resposta.salvo)
        val colunas = resposta.layout.colunas
        assertEquals(listOf("pedido", "estoque") + ids.filter { it != "pedido" && it != "estoque" }, colunas.map { it.id })
        assertEquals(ColunaLayout("pedido", false, "#112233"), colunas[0])
        assertTrue(colunas.drop(2).all { it.visivel })
    }

    @Test
    fun `visao ilegivel volta ao padrao sem quebrar a tela`() {
        val resposta = service(salvo("{isso nao e json")).obter(relatorio, dono)
        assertFalse(resposta.salvo)
        assertEquals(ids, resposta.layout.colunas.map { it.id })
    }

    @Test
    fun `code e deterministico, cabe no Code de 30 posicoes e muda com relatorio e dono`() {
        assertEquals(code, RelatorioVisaoService.code(relatorio, dono))
        assertEquals(30, code.length)
        assertTrue(code.matches(Regex("[0-9a-f]{30}")))
        assertTrue(code != RelatorioVisaoService.code(relatorio, "EmployeesInfo:8"))
        assertTrue(code != RelatorioVisaoService.code("outro", dono))
    }

    @Test
    fun `salvar cria a linha pessoal do dono com versao 1 e config v1`() {
        val repo = mock<RelatorioVisaoRepositorio>()
        service(repo).salvar(relatorio, dono, "Maria", LayoutVisao(1, listOf(ColunaLayout("estoque", true, "#AABBCC"), ColunaLayout("pedido", false))))

        val captor = argumentCaptor<RelatorioVisao>()
        verify(repo).gravar(captor.capture(), eq(false))
        val e = captor.firstValue
        assertEquals(code, e.Code)
        assertEquals(relatorio, e.U_Relatorio)
        assertEquals(dono, e.U_Dono)
        assertEquals("Maria", e.U_DonoNome)
        assertEquals("P", e.U_Visib)
        assertEquals(1, e.U_Versao)
        assertEquals(19, e.U_Alterado!!.length)
        assertEquals(
            """{"v":1,"colunas":[{"id":"estoque","visivel":true,"cor":"#AABBCC"},{"id":"pedido","visivel":false,"cor":null}],"calculadas":[]}""",
            e.U_Config,
        )
    }

    @Test
    fun `salvar de novo atualiza a mesma linha e sobe a versao`() {
        val repo = salvo("""{"v":1,"colunas":[],"calculadas":[]}""")
        service(repo).salvar(relatorio, dono, null, LayoutVisao(1, listOf(ColunaLayout("estoque"))))

        val captor = argumentCaptor<RelatorioVisao>()
        verify(repo).gravar(captor.capture(), eq(true))
        assertEquals(4, captor.firstValue.U_Versao)
        assertEquals(code, captor.firstValue.Code)
    }

    private fun recusa(layout: LayoutVisao, trecho: String) {
        val repo = mock<RelatorioVisaoRepositorio>()
        val ex = assertThrows<RelatorioVisaoException> { service(repo).salvar(relatorio, dono, null, layout) }
        assertEquals(HttpStatus.BAD_REQUEST, ex.status)
        assertTrue(ex.message.contains(trecho), ex.message)
        verify(repo, never()).gravar(any(), any())
    }

    @Test
    fun `validacao recusa id fora do catalogo, repetido, cor ruim, calculadas e versao desconhecida`() {
        recusa(LayoutVisao(1, listOf(ColunaLayout("nao-existe"))), "desconhecida")
        recusa(LayoutVisao(1, listOf(ColunaLayout("estoque"), ColunaLayout("estoque"))), "repetida")
        recusa(LayoutVisao(1, listOf(ColunaLayout("estoque", true, "vermelho"))), "Cor invalida")
        recusa(LayoutVisao(1, listOf(ColunaLayout("estoque", true, "#12345"))), "Cor invalida")
        recusa(LayoutVisao(1, listOf(ColunaLayout("estoque", true, "#12345G"))), "Cor invalida")
        recusa(LayoutVisao(2, listOf()), "Versao")
    }

    private val saldo = ColunaCalculada("c_abcd1234", " Saldo ", "{estoque} - {pedido}", "#112233", 0)

    @Test
    fun `salva calculada com nome sem espacos e a coluna dela no layout`() {
        val repo = mock<RelatorioVisaoRepositorio>()
        service(repo).salvar(
            relatorio, dono, null,
            LayoutVisao(1, listOf(ColunaLayout("estoque"), ColunaLayout("c_abcd1234", false, "#AABBCC")), listOf(saldo)),
        )

        val captor = argumentCaptor<RelatorioVisao>()
        verify(repo).gravar(captor.capture(), eq(false))
        val config = mapper.readTree(captor.firstValue.U_Config)
        assertEquals("Saldo", config["calculadas"][0]["nome"].asText())
        assertEquals("{estoque} - {pedido}", config["calculadas"][0]["formula"].asText())
        assertEquals(0, config["calculadas"][0]["casas"].asInt())
        assertEquals("c_abcd1234", config["colunas"][1]["id"].asText())
    }

    @Test
    fun `calculada precisa aparecer uma vez em colunas e formula ruim e recusada com o nome da coluna`() {
        recusa(LayoutVisao(1, listOf(ColunaLayout("estoque")), listOf(saldo)), "precisa aparecer")
        recusa(LayoutVisao(1, listOf(ColunaLayout("c_abcd1234"), ColunaLayout("c_abcd1234")), listOf(saldo)), "repetida")
        recusa(LayoutVisao(1, listOf(ColunaLayout("c_outro123")), listOf()), "desconhecida")
        recusa(LayoutVisao(1, listOf(ColunaLayout("c_abcd1234")), listOf(saldo.copy(formula = "{estoque} /"))), "Coluna calculada 'Saldo'")
        recusa(LayoutVisao(1, listOf(ColunaLayout("c_abcd1234")), listOf(saldo.copy(formula = "{estoque} / 0"))), "divisão por zero")
    }

    @Test
    fun `leitura devolve as calculadas, acrescenta a que faltar em colunas e descarta coluna de calculada removida`() {
        val json = """{"v":1,"colunas":[{"id":"c_velha000","visivel":true},{"id":"pedido","visivel":false}],
            "calculadas":[{"id":"c_abcd1234","nome":"Saldo","formula":"{estoque} - {pedido}","cor":null,"casas":2}]}"""

        val resposta = service(salvo(json)).obter(relatorio, dono)

        assertEquals(listOf("pedido") + ids.filter { it != "pedido" } + "c_abcd1234", resposta.layout.colunas.map { it.id })
        assertTrue(resposta.layout.colunas.last().visivel)
        assertEquals("Saldo", resposta.layout.calculadas.single().nome)
    }

    @Test
    fun `config salva com elemento nulo ou casas invalida nao derruba a leitura - volta ao padrao`() {
        val calc = """{"id":"c_abcd1234","nome":"Saldo","formula":"{estoque}","casas":%s}"""
        for (json in listOf(
            """{"v":1,"colunas":[null,{"id":"estoque"}],"calculadas":[]}""",
            """{"v":1,"colunas":[],"calculadas":[null]}""",
            """{"v":1,"colunas":[],"calculadas":[${calc.format("4.9")}]}""",
            """{"v":1,"colunas":[],"calculadas":[${calc.format("null")}]}""",
        )) {
            val resposta = service(salvo(json)).obter(relatorio, dono)
            assertFalse(resposta.salvo, json)
            assertEquals(ids, resposta.layout.colunas.map { it.id })
        }
    }

    @Test
    fun `config da fase 1 sem calculadas continua legivel`() {
        val resposta = service(salvo("""{"v":1,"colunas":[{"id":"estoque","visivel":false}],"calculadas":[]}""")).obter(relatorio, dono)
        assertTrue(resposta.layout.calculadas.isEmpty())
        assertFalse(resposta.layout.colunas.first().visivel)
    }

    @Test
    fun `cor nula e hexadecimal maiusculo ou minusculo passam`() {
        val repo = mock<RelatorioVisaoRepositorio>()
        service(repo).salvar(relatorio, dono, null, LayoutVisao(1, listOf(ColunaLayout("estoque", true, "#aBcDeF"), ColunaLayout("pedido", true, null))))
        verify(repo).gravar(any(), eq(false))
    }

    @Test
    fun `config acima de 64KB e recusada`() {
        val grande = object : br.andrew.sap.model.relatorio.CatalogoRelatorio {
            override val id = "grande"
            override val campos = (1..3000).map { br.andrew.sap.model.relatorio.CampoCatalogo("campo-numero-$it", "C$it", br.andrew.sap.model.relatorio.TipoCampo.TEXTO) }
        }
        val repo = mock<RelatorioVisaoRepositorio>()
        val ex = assertThrows<RelatorioVisaoException> {
            RelatorioVisaoService(repo, listOf(grande), mapper, true)
                .salvar("grande", dono, null, LayoutVisao(1, grande.campos.map { ColunaLayout(it.id, true, "#FFFFFF") }))
        }
        assertEquals(HttpStatus.BAD_REQUEST, ex.status)
        assertTrue(ex.message.contains("64 KB"))
        verify(repo, never()).gravar(any(), any())
    }

    @Test
    fun `relatorio desconhecido e 404 em leitura, gravacao e reset`() {
        val s = service(mock())
        assertEquals(HttpStatus.NOT_FOUND, assertThrows<RelatorioVisaoException> { s.obter("nada", dono) }.status)
        assertEquals(HttpStatus.NOT_FOUND, assertThrows<RelatorioVisaoException> { s.salvar("nada", dono, null, LayoutVisao()) }.status)
        assertEquals(HttpStatus.NOT_FOUND, assertThrows<RelatorioVisaoException> { s.redefinir("nada", dono) }.status)
    }

    @Test
    fun `flag desligada devolve o padrao sem tocar no SAP e recusa gravar e redefinir`() {
        val repo = mock<RelatorioVisaoRepositorio>()
        val s = service(repo, ativo = false)

        val resposta = s.obter(relatorio, dono)
        assertFalse(resposta.salvo)
        assertEquals(ids, resposta.layout.colunas.map { it.id })

        val gravar = assertThrows<RelatorioVisaoException> { s.salvar(relatorio, dono, null, LayoutVisao(1, listOf(ColunaLayout("estoque")))) }
        assertEquals("visao_desativada", gravar.erro)
        assertTrue(gravar.message.contains("fields.relatorio-visao"))
        assertEquals("visao_desativada", assertThrows<RelatorioVisaoException> { s.redefinir(relatorio, dono) }.erro)
        verifyNoInteractions(repo)
    }

    @Test
    fun `redefinir apaga a linha do dono e devolve o padrao`() {
        val repo = salvo("""{"v":1,"colunas":[{"id":"estoque","visivel":false}],"calculadas":[]}""")
        val resposta = service(repo).redefinir(relatorio, dono)

        verify(repo).remover(code)
        assertFalse(resposta.salvo)
        assertTrue(resposta.layout.colunas.all { it.visivel })
    }

    @Test
    fun `redefinir sem visao salva nao apaga nada`() {
        val repo = mock<RelatorioVisaoRepositorio>()
        service(repo).redefinir(relatorio, dono)
        verify(repo, never()).remover(any())
    }

    @Test
    fun `primeiro salvamento concorrente - a chave duplicada vira atualizacao da linha que o outro criou`() {
        val repo = mock<RelatorioVisaoRepositorio> {
            on { buscar(code) } doReturn null doReturn RelatorioVisao(Code = code, U_Versao = 1)
            on { gravar(any(), eq(false)) } doThrow RelatorioVisaoDuplicadaException(IllegalStateException("-2035 - already exists"))
        }
        service(repo).salvar(relatorio, dono, null, LayoutVisao(1, listOf(ColunaLayout("estoque"))))

        val captor = argumentCaptor<RelatorioVisao>()
        verify(repo).gravar(captor.capture(), eq(true))
        assertEquals(2, captor.firstValue.U_Versao)
        assertEquals(code, captor.firstValue.Code)
    }

    @Test
    fun `falha de gravacao sem linha criada por outro continua sendo erro`() {
        val repo = mock<RelatorioVisaoRepositorio> {
            on { buscar(code) } doReturn null
            on { gravar(any(), eq(false)) } doThrow IllegalStateException("SAP fora")
        }
        assertThrows<IllegalStateException> {
            service(repo).salvar(relatorio, dono, null, LayoutVisao(1, listOf(ColunaLayout("estoque"))))
        }
        verify(repo, never()).gravar(any(), eq(true))
    }

    @Test
    fun `falha que nao e chave duplicada propaga igual mesmo com a linha existindo, sem atualizar`() {
        val original = IllegalStateException("SAP fora")
        val repo = mock<RelatorioVisaoRepositorio> {
            on { buscar(code) } doReturn null doReturn RelatorioVisao(Code = code, U_Versao = 1)
            on { gravar(any(), eq(false)) } doThrow original
        }
        val erro = assertThrows<IllegalStateException> {
            service(repo).salvar(relatorio, dono, null, LayoutVisao(1, listOf(ColunaLayout("estoque"))))
        }
        assertTrue(erro === original)
        verify(repo, never()).gravar(any(), eq(true))
    }
}
