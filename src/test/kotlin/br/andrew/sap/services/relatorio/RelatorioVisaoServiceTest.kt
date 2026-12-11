package br.andrew.sap.services.relatorio

import br.andrew.sap.model.relatorio.CampoCatalogo
import br.andrew.sap.model.relatorio.CatalogoRelatorio
import br.andrew.sap.model.relatorio.ColunaCalculada
import br.andrew.sap.model.relatorio.ColunaLayout
import br.andrew.sap.model.relatorio.LayoutVisao
import br.andrew.sap.model.relatorio.RelatorioVisao
import br.andrew.sap.model.relatorio.RelatorioVisaoPreferencia
import br.andrew.sap.model.relatorio.TipoCampo
import br.andrew.sap.model.relatorio.Visibilidade
import br.andrew.sap.model.relatorio.Visibilidade.PRIVADA
import br.andrew.sap.model.relatorio.Visibilidade.PUBLICA
import br.andrew.sap.infrastructure.json.JacksonMappers
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpStatus

class RelatorioVisaoServiceTest {
    private val mapper = JacksonMappers.kotlin()
    private val rel = "necessidade-producao"
    private val repo = RepositorioEmMemoria()
    private val padroes = PadroesEmMemoria()
    private val ids = NecessidadeProducaoCatalogo().campos.map { it.id }

    private val ana = Ator("EmployeesInfo:1", "Ana", false)
    private val bia = Ator("EmployeesInfo:2", "Bia", false)
    private val adm = Ator("EmployeesInfo:9", "Admin", true)

    private fun servico(ativo: Boolean = true) = RelatorioVisaoService(repo, padroes, listOf(NecessidadeProducaoCatalogo()), mapper, ativo)
    private val s = servico()

    private fun layout(vararg ocultas: String) = LayoutVisao(1, ids.map { ColunaLayout(it, it !in ocultas) })

    private fun cria(ator: Ator, nome: String, vis: Visibilidade = PRIVADA, layout: LayoutVisao = layout()) = s.criar(rel, ator, nome, vis, layout)

    /** Status HTTP que a chamada produziria (200 se passou). */
    private fun status(bloco: () -> Any?): Int = try { bloco(); 200 } catch (e: RelatorioVisaoException) { e.status.value() }

    private fun erro(bloco: () -> Any?): RelatorioVisaoException = assertThrows { bloco() }

    // ------------------------------------------------------------------ padrao do sistema e leitura

    @Test
    fun `sem nenhuma visao devolve o catalogo todo visivel, sem visao e sem aviso`() {
        val r = s.minha(rel, ana)
        assertFalse(r.salvo)
        assertNull(r.visao)
        assertNull(r.aviso)
        assertEquals(ids, r.layout.colunas.map { it.id })
        assertTrue(r.layout.colunas.all { it.visivel && it.cor == null })
        assertEquals("Sem previsão", r.catalogo.campos.first { it.id == "semPrevisao" }.rotulo)
    }

    @Test
    fun `leitura descarta coluna que saiu do catalogo e acrescenta visivel a que entrou`() {
        val v = cria(ana, "Teste", layout = LayoutVisao(1, listOf(ColunaLayout("pedido", false, "#112233"), ColunaLayout("estoque"))))
        repo.linhas[v.visao.code]!!.U_Config =
            """{"v":1,"colunas":[{"id":"pedido","visivel":false,"cor":"#112233"},{"id":"antiga"},{"id":"estoque"},{"id":"pedido"}],"calculadas":[]}"""
        val lido = s.obter(rel, v.visao.code, ana).layout.colunas
        assertEquals(listOf("pedido", "estoque") + ids.filter { it != "pedido" && it != "estoque" }, lido.map { it.id })
        assertEquals(ColunaLayout("pedido", false, "#112233"), lido[0])
        assertTrue(lido.drop(2).all { it.visivel })
    }

    @Test
    fun `leitura acrescenta calculada que faltar em colunas e descarta coluna de calculada removida`() {
        val v = cria(ana, "Teste")
        repo.linhas[v.visao.code]!!.U_Config = """{"v":1,"colunas":[{"id":"c_velha000","visivel":true},{"id":"pedido","visivel":false}],
            "calculadas":[{"id":"c_abcd1234","nome":"Saldo","formula":"{estoque} - {pedido}","cor":null,"casas":2}]}"""
        val r = s.obter(rel, v.visao.code, ana)
        assertEquals(listOf("pedido") + ids.filter { it != "pedido" } + "c_abcd1234", r.layout.colunas.map { it.id })
        assertTrue(r.layout.colunas.last().visivel)
        assertEquals("Saldo", r.layout.calculadas.single().nome)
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
            val v = cria(ana, "Teste ${repo.linhas.size}")
            repo.linhas[v.visao.code]!!.U_Config = json
            assertEquals(ids, s.obter(rel, v.visao.code, ana).layout.colunas.map { it.id }, json)
        }
    }

    // ------------------------------------------------------------------ criar

    @Test
    fun `criar grava a linha com dono, nome, visibilidade, versao 1 e Code de 30 hex`() {
        val r = cria(ana, "  Minha producao  ", PUBLICA, layout("estoque"))
        val e = repo.linhas.values.single()
        assertEquals(r.visao.code, e.Code)
        assertTrue(Regex("^[0-9a-f]{30}$").matches(e.Code!!))
        assertEquals("Minha producao", e.Name)
        assertEquals(rel, e.U_Relatorio)
        assertEquals("EmployeesInfo:1", e.U_Dono)
        assertEquals("Ana", e.U_DonoNome)
        assertEquals("U", e.U_Visib)
        assertEquals(1, e.U_Versao)
        assertEquals(19, e.U_Alterado!!.length)
        assertNull(e.U_CopiaDe)
        assertTrue(r.visao.minha && r.visao.podeEditar)
        assertEquals(PUBLICA, r.visao.visibilidade)
        assertFalse(r.visao.padrao)
        assertFalse(r.layout.colunas.first { it.id == "estoque" }.visivel)
    }

    @Test
    fun `criar nao muda o padrao do usuario`() {
        cria(ana, "A")
        assertNull(s.minha(rel, ana).visao)
        assertTrue(padroes.linhas.isEmpty())
    }

    @Test
    fun `nome - 1 a 60 sem invisiveis, unico por dono sem diferenciar maiusculas, outro dono pode repetir`() {
        for (ruim in listOf("", "   ", "x".repeat(61), "a​b", "a\tb", "a\u0000b")) assertEquals(400, status { cria(ana, ruim) }, ruim)
        cria(ana, "x".repeat(60))
        cria(ana, "Saldo")
        val e = erro { cria(ana, "  SALDO ") }
        assertEquals(HttpStatus.CONFLICT, e.status)
        assertEquals("nome_em_uso", e.erro)
        cria(bia, "Saldo")
        assertEquals(2, repo.linhas.values.count { it.U_Dono == ana.dono })
    }

    @Test
    fun `limite de 50 visoes por dono e relatorio`() {
        repeat(RelatorioVisaoService.MAX_PROPRIAS) { cria(ana, "V$it") }
        assertEquals(400, status { cria(ana, "Mais uma") })
        cria(bia, "Da Bia")
    }

    @Test
    fun `Code repetido no create sorteia outro Code`() {
        repo.duplicadasNoProximoCreate = 2
        cria(ana, "A")
        assertEquals(1, repo.linhas.size)
        repo.duplicadasNoProximoCreate = 3
        assertEquals(409, status { cria(ana, "B") })
    }

    // ------------------------------------------------------------------ validacao reaproveitada (colunas e formulas)

    private val saldo = ColunaCalculada("c_abcd1234", " Saldo ", "{estoque} - {pedido}", "#112233", 0)

    @Test
    fun `calculada valida e gravada com nome aparado e volta na leitura`() {
        val r = cria(ana, "Com calculada", layout = LayoutVisao(1, listOf(ColunaLayout("estoque"), ColunaLayout("c_abcd1234", false, "#AABBCC")), listOf(saldo)))
        val config = mapper.readTree(repo.linhas[r.visao.code]!!.U_Config)
        assertEquals("Saldo", config["calculadas"][0]["nome"].asText())
        assertEquals(0, config["calculadas"][0]["casas"].asInt())
        assertEquals("c_abcd1234", r.layout.colunas.first { it.id == "c_abcd1234" }.id)
        assertEquals("Saldo", s.obter(rel, r.visao.code, ana).layout.calculadas.single().nome)
    }

    @Test
    fun `validacao recusa coluna fora do catalogo, repetida, cor ruim, calculada fora de colunas e formula ruim`() {
        fun recusa(l: LayoutVisao, trecho: String) {
            val e = erro { cria(ana, "x${repo.linhas.size}", layout = l) }
            assertEquals(HttpStatus.BAD_REQUEST, e.status)
            assertEquals("visao_invalida", e.erro)
            assertTrue(e.message.contains(trecho), e.message)
        }
        recusa(LayoutVisao(1, listOf(ColunaLayout("nao-existe"))), "desconhecida")
        recusa(LayoutVisao(1, listOf(ColunaLayout("estoque"), ColunaLayout("estoque"))), "repetida")
        recusa(LayoutVisao(1, listOf(ColunaLayout("estoque", true, "vermelho"))), "Cor invalida")
        recusa(LayoutVisao(1, listOf(ColunaLayout("estoque")), listOf(saldo)), "precisa aparecer")
        recusa(LayoutVisao(1, listOf(ColunaLayout("c_abcd1234")), listOf(saldo.copy(formula = "{estoque} /"))), "Coluna calculada 'Saldo'")
        recusa(LayoutVisao(1, listOf(ColunaLayout("c_abcd1234")), listOf(saldo.copy(formula = "{estoque} / 0"))), "divisão por zero")
        recusa(LayoutVisao(2, listOf()), "Versao")
        assertTrue(repo.linhas.isEmpty())
    }

    @Test
    fun `a mesma validacao vale na edicao e no PUT minha`() {
        val v = cria(ana, "A")
        val ruim = LayoutVisao(1, listOf(ColunaLayout("c_abcd1234")), listOf(saldo.copy(formula = "{xyz}")))
        assertEquals(400, status { s.alterar(rel, v.visao.code, ana, 1, null, null, ruim) })
        assertEquals(400, status { s.salvarMinha(rel, ana, ruim) })
        assertEquals(1, repo.linhas[v.visao.code]!!.U_Versao)
    }

    @Test
    fun `config acima de 64KB e recusada`() {
        val grande = object : CatalogoRelatorio {
            override val id = "grande"
            override val campos = (1..3000).map { CampoCatalogo("campo-numero-$it", "C$it", TipoCampo.TEXTO) }
        }
        val e = assertThrows<RelatorioVisaoException> {
            RelatorioVisaoService(repo, padroes, listOf(grande), mapper, true)
                .criar("grande", ana, "Grande", PRIVADA, LayoutVisao(1, grande.campos.map { ColunaLayout(it.id, true, "#FFFFFF") }))
        }
        assertEquals(HttpStatus.BAD_REQUEST, e.status)
        assertTrue(e.message.contains("64 KB"))
        assertTrue(repo.linhas.isEmpty())
    }

    // ------------------------------------------------------------------ matriz de permissoes

    @Test
    fun `visao PRIVADA - so o dono le, edita, apaga e copia (nem o admin)`() {
        val v = cria(ana, "Privada").visao
        val l = layout("pedido")
        for ((quem, esperado) in listOf(ana to 200, bia to 403, adm to 403)) {
            assertEquals(esperado, status { s.obter(rel, v.code, quem) }, "ler ${quem.nome}")
            assertEquals(esperado, status { s.copiar(rel, v.code, quem, "Copia ${quem.nome}") }, "copiar ${quem.nome}")
            assertEquals(esperado, status { s.definirPadrao(rel, quem, v.code) }, "padrao ${quem.nome}")
            assertEquals(esperado, status { s.alterar(rel, v.code, quem, repo.linhas[v.code]!!.U_Versao, "Novo ${quem.nome}", null, l) }, "editar ${quem.nome}")
        }
        for ((quem, esperado) in listOf(bia to 403, adm to 403, ana to 200)) {
            assertEquals(esperado, status { s.excluir(rel, v.code, quem) }, "apagar ${quem.nome}")
        }
        assertTrue(repo.linhas.isEmpty() || repo.linhas.values.none { it.Code == v.code })
    }

    @Test
    fun `visao PUBLICA - todos leem e copiam, so o dono e o admin editam e apagam, so o dono muda a visibilidade`() {
        val v = cria(ana, "Publica", PUBLICA).visao
        fun versao() = repo.linhas[v.code]!!.U_Versao
        assertEquals(200, status { s.obter(rel, v.code, bia) })
        assertEquals(200, status { s.obter(rel, v.code, adm) })
        assertEquals(403, status { s.alterar(rel, v.code, bia, versao(), "Da Bia", null, null) })
        assertEquals(403, status { s.alterar(rel, v.code, bia, versao(), null, null, layout("pedido")) })
        assertEquals(403, status { s.excluir(rel, v.code, bia) })
        assertEquals(403, status { s.alterar(rel, v.code, adm, versao(), null, PRIVADA, null) }, "admin nao muda visibilidade")
        assertEquals("U", repo.linhas[v.code]!!.U_Visib)

        val pelaBia = s.obter(rel, v.code, bia).visao
        assertFalse(pelaBia.podeEditar); assertFalse(pelaBia.minha)
        assertTrue(s.obter(rel, v.code, adm).visao.podeEditar)

        val editada = s.alterar(rel, v.code, adm, versao(), "Renomeada pelo admin", null, layout("pedido"))
        assertEquals("Renomeada pelo admin", editada.visao.nome)
        assertEquals("EmployeesInfo:1", repo.linhas[v.code]!!.U_Dono, "o dono nao muda")
        assertEquals("Ana", repo.linhas[v.code]!!.U_DonoNome)
        assertFalse(editada.layout.colunas.first { it.id == "pedido" }.visivel)

        assertEquals(200, status { s.excluir(rel, v.code, adm) })
        assertNull(repo.linhas[v.code])
    }

    @Test
    fun `dono muda a visibilidade nos dois sentidos e o outro usuario perde ou ganha o acesso na hora`() {
        val v = cria(ana, "Alterna").visao
        assertEquals(403, status { s.obter(rel, v.code, bia) })
        s.alterar(rel, v.code, ana, 1, null, PUBLICA, null)
        assertEquals(200, status { s.obter(rel, v.code, bia) })
        s.alterar(rel, v.code, ana, 2, null, PRIVADA, null)
        assertEquals(403, status { s.obter(rel, v.code, bia) })
        assertEquals(3, repo.linhas[v.code]!!.U_Versao)
    }

    @Test
    fun `visao inexistente ou de outro relatorio e 404 e relatorio desconhecido tambem`() {
        assertEquals(404, status { s.obter(rel, "naoexiste", ana) })
        val v = cria(ana, "A").visao
        repo.linhas[v.code]!!.U_Relatorio = "outro"
        assertEquals(404, status { s.obter(rel, v.code, ana) })
        assertEquals(404, status { s.excluir(rel, v.code, ana) })
        assertEquals(404, status { s.listar("nada", ana) })
        assertEquals(404, status { s.minha("nada", ana) })
        assertEquals(404, status { s.criar("nada", ana, "x", PRIVADA, layout()) })
    }

    // ------------------------------------------------------------------ versao (concorrencia otimista)

    @Test
    fun `alterar com versao velha e 409, sem versao e 400, com a certa sobe a versao`() {
        val v = cria(ana, "A").visao
        s.alterar(rel, v.code, ana, 1, null, null, layout("pedido"))
        val conflito = erro { s.alterar(rel, v.code, ana, 1, null, null, layout("estoque")) }
        assertEquals(HttpStatus.CONFLICT, conflito.status)
        assertEquals("versao_conflitante", conflito.erro)
        assertEquals(400, status { s.alterar(rel, v.code, ana, null, null, null, layout()) })
        assertEquals(400, status { s.alterar(rel, v.code, ana, 2, null, null, null) }, "nada para alterar")
        assertEquals(2, repo.linhas[v.code]!!.U_Versao)
        assertFalse(repo.linhas[v.code]!!.U_Config!!.contains("\"id\":\"estoque\",\"visivel\":false"))
        assertEquals(3, s.alterar(rel, v.code, ana, 2, null, null, layout("estoque")).visao.versao)
    }

    @Test
    fun `admin editando visao publica tambem passa pela versao`() {
        val v = cria(ana, "Publica", PUBLICA).visao
        s.alterar(rel, v.code, ana, 1, null, null, layout("pedido"))
        assertEquals(409, status { s.alterar(rel, v.code, adm, 1, "x", null, null) })
    }

    @Test
    fun `renomear respeita a unicidade do dono da visao, inclusive quando o admin renomeia`() {
        cria(ana, "Alfa"); val beta = cria(ana, "Beta", PUBLICA).visao
        assertEquals(409, status { s.alterar(rel, beta.code, ana, 1, "alfa", null, null) })
        assertEquals(409, status { s.alterar(rel, beta.code, adm, 1, "ALFA", null, null) })
        assertEquals(200, status { s.alterar(rel, beta.code, ana, 1, "BETA", null, null) }, "mudar so a caixa do proprio nome")
        assertEquals("BETA", repo.linhas[beta.code]!!.Name)
    }

    // ------------------------------------------------------------------ listagem

    @Test
    fun `listar devolve as proprias e as publicas dos outros, nunca as privadas dos outros, sem config`() {
        val minhaPriv = cria(bia, "Zeta privada").visao
        val minhaPub = cria(bia, "Alfa publica", PUBLICA).visao
        val deAna = cria(ana, "Da Ana publica", PUBLICA).visao
        cria(ana, "Da Ana privada")
        s.definirPadrao(rel, bia, deAna.code)

        val lista = s.listar(rel, bia).itens
        assertEquals(listOf(minhaPub.code, minhaPriv.code, deAna.code), lista.map { it.code }, "proprias primeiro, por nome")
        assertTrue(lista[0].minha && lista[0].podeEditar && !lista[0].padrao)
        val publicaAna = lista.first { it.code == deAna.code }
        assertFalse(publicaAna.minha); assertFalse(publicaAna.podeEditar); assertTrue(publicaAna.padrao)
        assertEquals("Ana", publicaAna.donoNome)
        assertEquals(PUBLICA, publicaAna.visibilidade)
        assertTrue(s.listar(rel, adm).itens.first { it.code == deAna.code }.podeEditar, "admin edita publica de outro")
        assertEquals(setOf(minhaPub.code, deAna.code), s.listar(rel, adm).itens.map { it.code }.toSet(), "admin so ve as publicas, nunca a privada de ninguem")
    }

    // ------------------------------------------------------------------ padrao

    @Test
    fun `padrao ligado a visao publica de outro usuario acompanha as edicoes do dono`() {
        val v = cria(ana, "Da Ana", PUBLICA, layout("pedido")).visao
        val r = s.definirPadrao(rel, bia, v.code)
        assertEquals(v.code, r.visao!!.code)
        assertTrue(r.visao!!.padrao && !r.visao!!.minha)
        assertFalse(r.layout.colunas.first { it.id == "pedido" }.visivel)

        s.alterar(rel, v.code, ana, 1, null, null, layout("estoque"))

        val depois = s.minha(rel, bia)
        assertEquals(v.code, depois.visao!!.code)
        assertEquals(2, depois.visao!!.versao)
        assertTrue(depois.layout.colunas.first { it.id == "pedido" }.visivel)
        assertFalse(depois.layout.colunas.first { it.id == "estoque" }.visivel)
        assertNull(depois.aviso)
    }

    @Test
    fun `padrao vira o do sistema com aviso quando a visao some ou deixa de ser publica (para quem nao e o dono)`() {
        val v = cria(ana, "Da Ana", PUBLICA, layout("pedido")).visao
        s.definirPadrao(rel, bia, v.code)

        s.alterar(rel, v.code, ana, 1, null, PRIVADA, null)
        var r = s.minha(rel, bia)
        assertNull(r.visao)
        assertEquals(RelatorioVisaoService.AVISO_PADRAO_INDISPONIVEL, r.aviso)
        assertEquals(ids, r.layout.colunas.map { it.id })
        assertTrue(r.layout.colunas.all { it.visivel })
        assertFalse(r.salvo)
        assertFalse(s.listar(rel, bia).itens.any { it.padrao })

        s.alterar(rel, v.code, ana, 2, null, PUBLICA, null)
        r = s.minha(rel, bia)
        assertEquals(v.code, r.visao!!.code)
        assertNull(r.aviso)

        s.excluir(rel, v.code, ana)
        r = s.minha(rel, bia)
        assertNull(r.visao)
        assertEquals(RelatorioVisaoService.AVISO_PADRAO_INDISPONIVEL, r.aviso)

        s.definirPadrao(rel, bia, null)
        assertNull(s.minha(rel, bia).aviso)
    }

    @Test
    fun `o dono mantem como padrao a propria visao ao deixa-la privada, e apagar o proprio padrao volta ao sistema sem aviso`() {
        val v = cria(ana, "Minha", PUBLICA, layout("pedido")).visao
        s.definirPadrao(rel, ana, v.code)
        s.alterar(rel, v.code, ana, 1, null, PRIVADA, null)
        val r = s.minha(rel, ana)
        assertEquals(v.code, r.visao!!.code)
        assertNull(r.aviso)

        s.excluir(rel, v.code, ana)
        val depois = s.minha(rel, ana)
        assertNull(depois.visao)
        assertNull(depois.aviso)
        assertEquals("SISTEMA", padroes.linhas[RelatorioVisaoService.codePadrao(rel, ana.dono)]!!.U_Visao)
    }

    @Test
    fun `definir padrao exige visao legivel e padrao nulo volta ao sistema`() {
        val privada = cria(ana, "Privada").visao
        assertEquals(403, status { s.definirPadrao(rel, bia, privada.code) })
        assertEquals(404, status { s.definirPadrao(rel, bia, "0".repeat(30)) })
        assertEquals(400, status { s.definirPadrao(rel, bia, "naoexiste") })
        assertTrue(padroes.linhas.isEmpty())
        s.definirPadrao(rel, ana, privada.code)
        assertEquals(privada.code, s.minha(rel, ana).visao!!.code)
        assertNull(s.definirPadrao(rel, ana, null).visao)
        assertEquals(1, padroes.linhas.size, "uma linha de preferencia por relatorio e dono")
    }

    @Test
    fun `preferencia concorrente na primeira gravacao vira atualizacao`() {
        val v = cria(ana, "A").visao
        val outroPadroes = object : RelatorioVisaoPadraoRepositorio by padroes {
            var primeira = true
            override fun buscar(code: String): RelatorioVisaoPreferencia? =
                if (primeira) { primeira = false; null } else padroes.buscar(code)
        }
        padroes.criar(RelatorioVisaoPreferencia(RelatorioVisaoService.codePadrao(rel, ana.dono), "x", rel, ana.dono, "SISTEMA"))
        RelatorioVisaoService(repo, outroPadroes, listOf(NecessidadeProducaoCatalogo()), mapper, true).definirPadrao(rel, ana, v.code)
        assertEquals(v.code, padroes.linhas.values.single().U_Visao)
    }

    // ------------------------------------------------------------------ copia

    @Test
    fun `copia e uma visao PRIVADA do copiador, independente da original`() {
        val origem = cria(ana, "Original", PUBLICA, layout("pedido", "estoque")).visao
        val copia = s.copiar(rel, origem.code, bia, "Minha copia")

        assertNotEquals(origem.code, copia.visao.code)
        assertEquals(PRIVADA, copia.visao.visibilidade)
        assertTrue(copia.visao.minha)
        val linha = repo.linhas[copia.visao.code]!!
        assertEquals(bia.dono, linha.U_Dono)
        assertEquals("Bia", linha.U_DonoNome)
        assertEquals(origem.code, linha.U_CopiaDe)
        assertEquals(1, linha.U_Versao)
        assertEquals(repo.linhas[origem.code]!!.U_Config, linha.U_Config)
        assertFalse(copia.layout.colunas.first { it.id == "pedido" }.visivel)

        s.alterar(rel, origem.code, ana, 1, null, null, layout())
        assertEquals(linha.U_Config, repo.linhas[copia.visao.code]!!.U_Config, "editar a original nao mexe na copia")
        s.excluir(rel, origem.code, ana)
        assertNotNull(repo.linhas[copia.visao.code], "apagar a original nao apaga a copia")
        assertEquals(200, status { s.alterar(rel, copia.visao.code, bia, 1, null, null, layout("emProducao")) })
        assertEquals(403, status { s.obter(rel, copia.visao.code, ana) }, "a copia e privada da Bia")
    }

    @Test
    fun `copia exige nome valido e livre`() {
        val origem = cria(ana, "Original", PUBLICA).visao
        s.copiar(rel, origem.code, bia, "Copia")
        assertEquals(409, status { s.copiar(rel, origem.code, bia, "copia") })
        assertEquals(400, status { s.copiar(rel, origem.code, bia, "  ") })
        assertEquals(404, status { s.copiar(rel, "naoexiste", bia, "x") })
    }

    // ------------------------------------------------------------------ fase 1: linha pessoal e /minha

    private val codeLegado get() = RelatorioVisaoService.code(rel, ana.dono)

    private fun linhaFase1(config: String = """{"v":1,"colunas":[{"id":"estoque","visivel":false}],"calculadas":[]}"""): RelatorioVisao {
        val e = RelatorioVisao(codeLegado, codeLegado, rel, ana.dono, "Ana", "P", null, 15, "2026-12-01T10:00:00", config)
        repo.linhas[codeLegado] = e
        return e
    }

    @Test
    fun `linha da fase 1 aparece como Minha visualizacao, e o padrao e vale no minha`() {
        linhaFase1()
        val lista = s.listar(rel, ana).itens
        val item = lista.single()
        assertEquals(codeLegado, item.code)
        assertEquals("Minha visualização", item.nome)
        assertTrue(item.minha && item.padrao && item.podeEditar)
        assertEquals(PRIVADA, item.visibilidade)
        assertEquals(15, item.versao)

        val r = s.minha(rel, ana)
        assertTrue(r.salvo)
        assertEquals(codeLegado, r.visao!!.code)
        assertFalse(r.layout.colunas.first { it.id == "estoque" }.visivel)
        assertEquals("Minha visualização", s.obter(rel, codeLegado, ana).visao.nome)
    }

    @Test
    fun `PUT minha com padrao que e QUALQUER visao nomeada do usuario exige code e versao - sem eles 400, code de outra visao 409 padrao_alterado, versao velha 409`() {
        linhaFase1()
        val outra = cria(ana, "Outra", layout = layout("estoque")).visao
        s.definirPadrao(rel, ana, outra.code)
        val antes = repo.linhas[outra.code]!!.U_Config

        assertEquals(400, status { s.salvarMinha(rel, ana, layout("emProducao")) })
        assertEquals(400, status { s.salvarMinha(rel, ana, layout("emProducao"), code = outra.code) })
        assertEquals(400, status { s.salvarMinha(rel, ana, layout("emProducao"), versao = 1) })
        val outroCode = erro { s.salvarMinha(rel, ana, layout("emProducao"), code = codeLegado, versao = 15) }
        assertEquals(HttpStatus.CONFLICT, outroCode.status); assertEquals("padrao_alterado", outroCode.erro)
        val velha = erro { s.salvarMinha(rel, ana, layout("emProducao"), code = outra.code, versao = 7) }
        assertEquals(HttpStatus.CONFLICT, velha.status); assertEquals("versao_conflitante", velha.erro)
        assertEquals(400, status { s.salvarMinha(rel, ana, layout("emProducao"), code = "naoexiste", versao = 1) })
        assertEquals(antes, repo.linhas[outra.code]!!.U_Config, "nada foi sobrescrito")
        assertEquals(15, repo.linhas[codeLegado]!!.U_Versao)

        s.salvarMinha(rel, ana, layout("emProducao"), code = outra.code, versao = 1)
        assertEquals(2, repo.linhas[outra.code]!!.U_Versao)
        assertEquals(15, repo.linhas[codeLegado]!!.U_Versao, "a linha da fase 1 nao foi tocada")
    }

    @Test
    fun `a linha da fase 1 como padrao tambem exige code e versao, e ao gravar ganha o nome Minha visualizacao`() {
        linhaFase1()
        assertEquals(400, status { s.salvarMinha(rel, ana, layout("pedido")) })
        assertEquals(15, repo.linhas[codeLegado]!!.U_Versao)

        s.salvarMinha(rel, ana, layout("pedido"), code = codeLegado, versao = 15)
        val e = repo.linhas[codeLegado]!!
        assertEquals(16, e.U_Versao)
        assertEquals("Minha visualização", e.Name, "o nome deixa de ser o Code ao gravar")
        assertEquals("P", e.U_Visib)
        assertEquals(setOf("U_Config", "Name", "U_Versao", "U_Alterado"), repo.atualizacoes.last().second.keys, "PATCH sem dono, visibilidade nem copia")
        assertFalse(s.minha(rel, ana).layout.colunas.first { it.id == "pedido" }.visivel)
    }

    @Test
    fun `aba antiga nao grava na visao errada - outra aba trocou o padrao e o PUT minha da aba velha da 409 sem tocar em nada`() {
        val a = cria(ana, "A", layout = layout("pedido")).visao
        val b = cria(ana, "B", layout = layout("estoque")).visao
        s.definirPadrao(rel, ana, a.code)
        val abaVelha = s.minha(rel, ana).visao!!                     // a aba leu A v1
        s.definirPadrao(rel, ana, b.code)                            // outra aba mudou o padrao para B

        val e = erro { s.salvarMinha(rel, ana, layout("emProducao"), code = abaVelha.code, versao = abaVelha.versao) }

        assertEquals("padrao_alterado", e.erro)
        assertEquals(1, repo.linhas[a.code]!!.U_Versao)
        assertEquals(1, repo.linhas[b.code]!!.U_Versao)
        assertTrue(repo.atualizacoes.isEmpty())
    }

    @Test
    fun `visao chamada Minha visualizacao NAO e tratada como pessoal - propria, publica ou copia exigem code e versao como qualquer outra`() {
        val propria = cria(ana, "Minha visualização", layout = layout("estoque")).visao
        s.definirPadrao(rel, ana, propria.code)
        assertEquals(400, status { s.salvarMinha(rel, ana, layout("pedido")) })
        assertEquals(1, repo.linhas[propria.code]!!.U_Versao)

        val publicaDaBia = cria(bia, "Minha visualização", PUBLICA).visao
        val copia = s.copiar(rel, publicaDaBia.code, ana, "Minha visualização (copia)").visao
        repo.linhas[copia.code]!!.Name = "minha VISUALIZAÇÃO"
        s.definirPadrao(rel, ana, copia.code)
        assertEquals(400, status { s.salvarMinha(rel, ana, layout("pedido")) })
        assertEquals(1, repo.linhas[copia.code]!!.U_Versao)
    }

    @Test
    fun `PUT minha sem padrao ou com padrao do sistema cria uma visao PRIVADA Minha visualizacao com Code NOVO e a define como padrao`() {
        val r = s.salvarMinha(rel, ana, layout("pedido"))
        val e = repo.linhas.values.single()
        assertTrue(Regex("^[0-9a-f]{30}$").matches(e.Code!!))
        assertNotEquals(codeLegado, e.Code)
        assertEquals("Minha visualização", e.Name)
        assertEquals("P", e.U_Visib)
        assertEquals(1, e.U_Versao)
        assertEquals(e.Code, r.visao!!.code)
        assertTrue(r.salvo)
        assertEquals(e.Code, padroes.linhas.values.single().U_Visao)

        assertEquals(400, status { s.salvarMinha(rel, ana, layout("estoque")) }, "agora o padrao e uma visao nomeada: pede code e versao")
        s.salvarMinha(rel, ana, layout("estoque"), code = e.Code, versao = 1)
        assertEquals(1, repo.linhas.size)
        assertEquals(2, repo.linhas[e.Code]!!.U_Versao)
    }

    @Test
    fun `PUT minha cria Minha visualizacao (2), (3) e assim por diante quando o nome ja esta em uso, inclusive pela linha da fase 1 que nao e o padrao`() {
        val existente = cria(ana, "Minha visualização").visao                     // padrao continua o do sistema
        s.salvarMinha(rel, ana, layout("pedido"))
        assertEquals(2, repo.linhas.size)
        assertEquals(1, repo.linhas[existente.code]!!.U_Versao, "a visao existente nao e reaproveitada nem tocada")
        assertEquals(setOf("Minha visualização", "Minha visualização (2)"), s.listar(rel, ana).itens.map { it.nome }.toSet())

        s.definirPadrao(rel, ana, null)
        s.salvarMinha(rel, ana, layout("pedido"))
        assertTrue("Minha visualização (3)" in s.listar(rel, ana).itens.map { it.nome })

        linhaFase1()
        s.definirPadrao(rel, ana, null)                                              // a da fase 1 existe mas nao e o padrao
        s.salvarMinha(rel, ana, layout("pedido"))
        assertTrue("Minha visualização (4)" in s.listar(rel, ana).itens.map { it.nome })
        assertEquals(15, repo.linhas[codeLegado]!!.U_Versao)
    }

    @Test
    fun `recriar depois de apagar gera Code novo e comeca na versao 1`() {
        s.salvarMinha(rel, ana, layout("pedido"))
        val primeiro = repo.linhas.values.single().Code!!
        s.excluir(rel, primeiro, ana)
        assertTrue(repo.linhas.isEmpty())
        s.definirPadrao(rel, ana, null)

        s.salvarMinha(rel, ana, layout("emProducao"))
        val segunda = repo.linhas.values.single()
        assertNotEquals(primeiro, segunda.Code)
        assertEquals(1, segunda.U_Versao)
        assertEquals(segunda.Code, s.minha(rel, ana).visao!!.code)
    }

    @Test
    fun `PUT minha com a visao publica de outra pessoa como padrao cria a propria visao privada e a define como padrao - a publica nao e tocada`() {
        val publica = cria(bia, "Da Bia", PUBLICA, layout("pedido")).visao
        s.definirPadrao(rel, ana, publica.code)
        val antes = repo.linhas[publica.code]!!.U_Config

        val r = s.salvarMinha(rel, ana, layout("estoque"), code = publica.code)       // code da publica e aceito (e o padrao efetivo)

        assertEquals(antes, repo.linhas[publica.code]!!.U_Config)
        assertEquals(1, repo.linhas[publica.code]!!.U_Versao)
        val nova = repo.linhas.values.single { it.U_Dono == ana.dono }
        assertEquals("P", nova.U_Visib)
        assertEquals(nova.Code, r.visao!!.code)
        assertEquals(nova.Code, padroes.linhas[RelatorioVisaoService.codePadrao(rel, ana.dono)]!!.U_Visao)
        assertFalse(r.layout.colunas.first { it.id == "estoque" }.visivel)
    }

    @Test
    fun `PUT minha com code de uma visao que nao e o padrao efetivo agora e 409 mesmo quando o padrao e o do sistema ou uma publica de outro`() {
        val a = cria(ana, "A").visao
        s.definirPadrao(rel, ana, a.code)
        s.definirPadrao(rel, ana, null)                                                // outra aba voltou ao sistema
        assertEquals(409, status { s.salvarMinha(rel, ana, layout("pedido"), code = a.code, versao = 1) })

        val publica = cria(bia, "Da Bia", PUBLICA).visao
        s.definirPadrao(rel, ana, publica.code)
        assertEquals(409, status { s.salvarMinha(rel, ana, layout("pedido"), code = a.code, versao = 1) })
        assertEquals(1, repo.linhas.values.count { it.U_Dono == ana.dono })
    }

    @Test
    fun `nome Minha visualizacao ja usado pela linha da fase 1 conflita ao criar outra`() {
        linhaFase1()
        assertEquals(409, status { cria(ana, "minha visualização") })
    }

    @Test
    fun `DELETE minha NUNCA apaga visao - so volta ao padrao do sistema, mesmo quando o padrao e uma visao publica do proprio usuario usada por outros`() {
        val publica = cria(ana, "Publica da Ana", PUBLICA, layout("pedido")).visao
        s.definirPadrao(rel, ana, publica.code)
        s.definirPadrao(rel, bia, publica.code)
        linhaFase1()

        val r = s.redefinirMinha(rel, ana)

        assertNull(r.visao); assertNull(r.aviso); assertFalse(r.salvo)
        assertNotNull(repo.linhas[publica.code], "a publica continua la")
        assertNotNull(repo.linhas[codeLegado], "a pessoal da fase 1 tambem")
        assertEquals("SISTEMA", padroes.linhas[RelatorioVisaoService.codePadrao(rel, ana.dono)]!!.U_Visao)
        val daBia = s.minha(rel, bia)
        assertEquals(publica.code, daBia.visao!!.code, "quem usava a publica continua usando")
        assertNull(daBia.aviso)
        assertEquals(1, repo.linhas[publica.code]!!.U_Versao)

        s.redefinirMinha(rel, ana)
        assertEquals(2, repo.linhas.size)
    }

    @Test
    fun `DELETE minha com padrao pessoal da fase 1 tambem so desliga - a linha continua e e apagada so por DELETE de visao`() {
        linhaFase1()
        s.redefinirMinha(rel, ana)
        assertNotNull(repo.linhas[codeLegado])
        assertNull(s.minha(rel, ana).visao)
        s.excluir(rel, codeLegado, ana)
        assertTrue(repo.linhas.isEmpty())
    }

    @Test
    fun `explicito padrao do sistema vence a linha da fase 1`() {
        linhaFase1()
        s.definirPadrao(rel, ana, null)
        assertNull(s.minha(rel, ana).visao)
        assertNotNull(repo.linhas[codeLegado])
    }

    // ------------------------------------------------------------------ flag desligada

    @Test
    fun `flag desligada - leitura devolve o padrao e a lista vazia sem tocar no SAP, escrita e 409`() {
        val off = servico(ativo = false)
        assertTrue(off.listar(rel, ana).itens.isEmpty())
        val r = off.minha(rel, ana)
        assertNull(r.visao); assertFalse(r.salvo)
        assertEquals(ids, r.layout.colunas.map { it.id })
        assertEquals(404, status { off.obter(rel, "x", ana) })
        for (acao in listOf<() -> Any?>(
            { off.criar(rel, ana, "x", PRIVADA, layout()) }, { off.alterar(rel, "x", ana, 1, "n", null, null) }, { off.excluir(rel, "x", ana) },
            { off.copiar(rel, "x", ana, "n") }, { off.definirPadrao(rel, ana, null) }, { off.salvarMinha(rel, ana, layout()) }, { off.redefinirMinha(rel, ana) },
        )) {
            val e = erro(acao)
            assertEquals(HttpStatus.CONFLICT, e.status)
            assertEquals("visao_desativada", e.erro)
            assertTrue(e.message.contains("fields.relatorio-visao"))
        }
        assertTrue(repo.linhas.isEmpty() && padroes.linhas.isEmpty())
    }

    @Test
    fun `code da linha pessoal da fase 1 e deterministico e com 30 hex`() {
        assertEquals(30, codeLegado.length)
        assertTrue(codeLegado.matches(Regex("^[0-9a-f]{30}$")), "Code deve ser 30 hex minusculos")
        assertEquals(codeLegado, RelatorioVisaoService.code(rel, ana.dono))
        assertNotEquals(codeLegado, RelatorioVisaoService.codePadrao(rel, ana.dono))
        assertNotEquals(RelatorioVisaoService.codePadrao(rel, ana.dono), RelatorioVisaoService.codePadrao(rel, bia.dono))
    }

    @Test
    fun `visibilidade guardada desconhecida conta como privada`() {
        assertEquals(PRIVADA, Visibilidade.doSap(null))
        assertEquals(PRIVADA, Visibilidade.doSap("X"))
        assertEquals(PUBLICA, Visibilidade.doSap("U"))
    }

    // ------------------------------------------------------------------ Code do cliente: formato antes de qualquer consulta

    @Test
    fun `Code fora de 30 hex minusculos e 404 em todas as rotas de {code} sem nenhuma consulta ao SAP, inclusive tentativa de injecao no filtro`() {
        val ruins = listOf("x' or Code ne '", "naoexiste", "A".repeat(30), "a".repeat(29), "a".repeat(31), "", " ", "%27", "0".repeat(29) + "'")
        for (code in ruins) {
            assertEquals(404, status { s.obter(rel, code, ana) }, code)
            assertEquals(404, status { s.alterar(rel, code, ana, 1, "n", null, null) }, code)
            assertEquals(404, status { s.excluir(rel, code, ana) }, code)
            assertEquals(404, status { s.copiar(rel, code, ana, "Copia") }, code)
            assertEquals(400, status { s.definirPadrao(rel, ana, code) }, code)
        }
        assertEquals(0, repo.consultas, "nenhuma consulta ao SAP para Code invalido")
        assertTrue(padroes.linhas.isEmpty())
    }

    @Test
    fun `a linha devolvida precisa ter exatamente o Code pedido`() {
        val v = cria(ana, "A").visao
        val outroRepo = object : RelatorioVisaoRepositorio by repo {
            override fun buscar(code: String) = repo.buscar(v.code)
        }
        val servico = RelatorioVisaoService(outroRepo, padroes, listOf(NecessidadeProducaoCatalogo()), mapper, true)
        assertEquals(404, status { servico.obter(rel, "f".repeat(30), ana) }, "o repo devolveu a linha de outro Code: nao vale")
        assertEquals(200, status { servico.obter(rel, v.code, ana) })
    }

    // ------------------------------------------------------------------ PATCH parcial

    @Test
    fun `alterar manda so os campos alterados mais versao e data - editar o layout nao reenvia visibilidade, nome nem dono`() {
        val v = cria(ana, "Publica", PUBLICA).visao
        s.alterar(rel, v.code, ana, 1, null, null, layout("pedido"))
        assertEquals(setOf("U_Config", "U_Versao", "U_Alterado"), repo.atualizacoes.last().second.keys)
        s.alterar(rel, v.code, ana, 2, "Outro nome", null, null)
        assertEquals(setOf("Name", "U_Versao", "U_Alterado"), repo.atualizacoes.last().second.keys)
        s.alterar(rel, v.code, ana, 3, null, PRIVADA, null)
        assertEquals(setOf("U_Visib", "U_Versao", "U_Alterado"), repo.atualizacoes.last().second.keys)
    }

    @Test
    fun `edicao do admin nao desfaz a mudanca de visibilidade do dono - versao velha 409, privada 403, e com a versao certa so o campo editado`() {
        val v = cria(ana, "Publica", PUBLICA).visao
        s.alterar(rel, v.code, ana, 1, null, null, layout("pedido"))            // versao 2
        s.alterar(rel, v.code, ana, 2, null, PRIVADA, null)                    // versao 3: o dono esconde a visao
        assertEquals(403, status { s.alterar(rel, v.code, adm, 3, "Pelo admin", null, null) }, "privada: nem o admin edita")
        assertEquals(403, status { s.alterar(rel, v.code, adm, 2, "Pelo admin", null, null) })
        assertEquals("P", repo.linhas[v.code]!!.U_Visib)
        assertEquals("Publica", repo.linhas[v.code]!!.Name)

        s.alterar(rel, v.code, ana, 3, null, PUBLICA, null)                    // versao 4: publica de novo
        assertEquals(409, status { s.alterar(rel, v.code, adm, 3, "Pelo admin", null, null) }, "o admin leu a 3 e ja esta na 4")
        s.alterar(rel, v.code, adm, 4, "Pelo admin", null, null)
        assertEquals("U", repo.linhas[v.code]!!.U_Visib)
        assertEquals("Pelo admin", repo.linhas[v.code]!!.Name)
        assertEquals(setOf("Name", "U_Versao", "U_Alterado"), repo.atualizacoes.last().second.keys, "o PATCH do admin nao carrega a visibilidade")
    }

    @Test
    fun `preferencia tambem e atualizada so no campo U_Visao`() {
        val v = cria(ana, "A").visao
        s.definirPadrao(rel, ana, v.code)
        s.definirPadrao(rel, ana, null)
        assertEquals("SISTEMA", padroes.linhas.values.single().U_Visao)
    }

    // ------------------------------------------------------------------ origem da copia e listagem

    @Test
    fun `copiaDe so aparece para quem consegue ler a origem`() {
        val origem = cria(ana, "Original", PUBLICA).visao
        val copia = s.copiar(rel, origem.code, bia, "Copia").visao
        assertEquals(origem.code, copia.copiaDe)
        assertEquals(origem.code, s.listar(rel, bia).itens.first { it.code == copia.code }.copiaDe)
        assertEquals(origem.code, s.obter(rel, copia.code, bia).visao.copiaDe)

        s.alterar(rel, origem.code, ana, 1, null, PRIVADA, null)
        assertNull(s.listar(rel, bia).itens.first { it.code == copia.code }.copiaDe)
        assertNull(s.obter(rel, copia.code, bia).visao.copiaDe)
        s.definirPadrao(rel, bia, copia.code)
        assertNull(s.minha(rel, bia).visao!!.copiaDe)
        assertEquals(origem.code, repo.linhas[copia.code]!!.U_CopiaDe, "o registro de auditoria continua gravado")
    }

    @Test
    fun `listagem sinaliza truncamento quando ha mais publicas que o teto, e as proprias nunca ficam de fora`() {
        repeat(RelatorioVisaoService.MAX_PUBLICAS + 5) { i ->
            val code = "%030x".format(i + 1)
            repo.linhas[code] = RelatorioVisao(code, "Pub $i", rel, bia.dono, "Bia", "U", null, 1, null, null)
        }
        val propria = cria(ana, "So minha").visao
        val r = s.listar(rel, ana)
        assertTrue(r.truncada)
        assertEquals(RelatorioVisaoService.MAX_PUBLICAS + 1, r.itens.size)
        assertEquals(propria.code, r.itens.first().code, "as proprias vem primeiro")
        assertFalse(s.listar("necessidade-producao", ana).itens.isEmpty())
    }

    @Test
    fun `sem passar do teto a listagem nao e truncada`() {
        cria(bia, "Pub", PUBLICA)
        assertFalse(s.listar(rel, ana).truncada)
    }

    @Test
    fun `unicidade de nome e limite de 50 consultam so as visoes do dono, nao o relatorio inteiro`() {
        repeat(30) { cria(bia, "B$it", PUBLICA) }
        val antes = repo.consultas
        cria(ana, "Primeira")
        assertEquals(1, repo.consultas - antes, "uma consulta (as do dono) para checar nome e teto")
    }

    // ------------------------------------------------------------------ compensacao do PUT minha

    private class PadroesQueFalham(val de: RelatorioVisaoPadraoRepositorio, var falhas: Int) : RelatorioVisaoPadraoRepositorio by de {
        override fun criar(entidade: RelatorioVisaoPreferencia) { if (falhas-- > 0) error("SAP fora do ar") else de.criar(entidade) }
        override fun atualizar(code: String, campos: Map<String, Any?>) { if (falhas-- > 0) error("SAP fora do ar") else de.atualizar(code, campos) }
    }

    @Test
    fun `PUT minha - se a preferencia falha a visao recem criada e apagada, e a nova tentativa cria exatamente uma`() {
        val falhando = PadroesQueFalham(padroes, falhas = 1)
        val servico = RelatorioVisaoService(repo, falhando, listOf(NecessidadeProducaoCatalogo()), mapper, true)

        val e = assertThrows<IllegalStateException> { servico.salvarMinha(rel, ana, layout("pedido")) }

        assertEquals("SAP fora do ar", e.message)
        assertTrue(repo.linhas.isEmpty(), "a visao criada foi desfeita")
        assertEquals(1, repo.criacoes)
        assertTrue(padroes.linhas.isEmpty())

        servico.salvarMinha(rel, ana, layout("pedido"))
        assertEquals(1, repo.linhas.size, "exatamente uma, sem orfas")
        assertEquals(2, repo.criacoes)
        assertEquals(repo.linhas.keys.single(), padroes.linhas.values.single().U_Visao)
        assertEquals("Minha visualização", repo.linhas.values.single().Name, "sem sufixo (2): a orfa nao ficou")
    }

    @Test
    fun `PUT minha - se ate o desfazer falha o erro original sobe e nada mais quebra`() {
        val falhando = PadroesQueFalham(padroes, falhas = 1)
        val repoQueNaoApaga = object : RelatorioVisaoRepositorio by repo {
            override fun remover(code: String) = error("remocao tambem falhou")
        }
        val servico = RelatorioVisaoService(repoQueNaoApaga, falhando, listOf(NecessidadeProducaoCatalogo()), mapper, true)

        assertEquals("SAP fora do ar", assertThrows<IllegalStateException> { servico.salvarMinha(rel, ana, layout("pedido")) }.message)
        assertEquals(1, repo.linhas.size, "o que nao deu para apagar fica (e so e orfa ate o proximo ciclo; o erro foi registrado)")
    }

    @Test
    fun `PUT minha - preferencia gravada mas resposta perdida - a visao e mantida e e o padrao, sem erro`() {
        val aplicaEFalha = object : RelatorioVisaoPadraoRepositorio by padroes {
            override fun criar(entidade: RelatorioVisaoPreferencia) { padroes.criar(entidade); error("resposta perdida") }
        }
        val servico = RelatorioVisaoService(repo, aplicaEFalha, listOf(NecessidadeProducaoCatalogo()), mapper, true)

        val r = servico.salvarMinha(rel, ana, layout("pedido"))

        val e = repo.linhas.values.single()
        assertEquals(e.Code, r.visao!!.code)
        assertEquals(e.Code, padroes.linhas.values.single().U_Visao)
        assertEquals(1, repo.criacoes)
    }

    @Test
    fun `PUT minha - se nem a releitura da preferencia funciona a visao NAO e apagada e o erro original sobe`() {
        val tudoFalha = object : RelatorioVisaoPadraoRepositorio by padroes {
            var escritaFalhou = false
            override fun buscar(code: String): RelatorioVisaoPreferencia? = if (!escritaFalhou) null else error("leitura falhou")
            override fun criar(entidade: RelatorioVisaoPreferencia) { escritaFalhou = true; error("SAP fora do ar") }
        }
        val servico = RelatorioVisaoService(repo, tudoFalha, listOf(NecessidadeProducaoCatalogo()), mapper, true)

        assertEquals("SAP fora do ar", assertThrows<IllegalStateException> { servico.salvarMinha(rel, ana, layout("pedido")) }.message)

        assertEquals(1, repo.linhas.size, "sem confirmacao nao se apaga")
    }
}
