package br.andrew.sap.services.comercial.correcao

import br.andrew.sap.services.comercial.ListaCorrecaoPendencias
import org.mockito.kotlin.mock
import br.andrew.sap.services.comercial.correcao.ClasseCorrecao.*
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.core.io.ClassPathResource
import java.math.BigDecimal

/** As receitas sao conferidas com as linhas reais da lista de producao (levantamento de 2026-12-29, somente leitura). */
class PlanejadorCorrecaoTest {
    private val producao = CatalogoCorrecoes("SBOGRUPOROVEMA")
    private fun item(id: String) = producao.buscar(id)!!
    private fun operacoes(id: String) = PlanejadorCorrecao.planejar(item(id)).operacoes
    private inline fun <reified T> List<OperacaoCorrecao>.de() = filterIsInstance<T>()

    @Test
    fun `toda linha da lista tem receita valida`() {
        assertEquals(104, producao.itens.size)
        producao.itens.forEach { PlanejadorCorrecao.planejar(it) }
        assertEquals(mapOf(DEVOLUCAO_APROPRIADA to 25, RECREDITO_SEM_CONCILIACAO to 11, DEVOLUCAO_SEM_APROPRIACAO to 5,
            APROPRIACAO_DUPLICADA to 1, ENTREGA_SEM_APROPRIACAO to 12, DEVOLUCAO_AVULSA to 1,
            STATUS_CONTRATO to 6, DEVOLUCAO_SEM_RECLASSIFICACAO to 1, AJUSTE_SPREAD to 29, ADIANTAMENTO_CENTAVOS_NAO_PAGO to 1,
            ADIANTAMENTO_PAGO_A_MENOR to 1, ENTREGA_CANCELADA_APROPRIADA to 4, ENTREGA_CANCELADA_RECLASSIFICADA to 6, APROPRIACAO_NOTA_ERRADA to 1),
            producao.itens.groupingBy { it.classe }.eachCount())
    }

    @Test
    fun `o que depende de decisao do financeiro ou nao e pendencia fica fora da lista`() {
        val documentos = producao.itens.flatMap { it.esperado.documentos }.filter { it.tipo == "NOTA" || it.tipo == "ODPI" }.map { it.docNum }
        listOf("76129", "61645", "58665", "59002").forEach { assertFalse(it in documentos, it) }
    }

    @Test
    fun `lista nao tem codigo nem nome de cliente e a marca cabe no historico`() {
        listOf("producao", "homolog").map { ClassPathResource("correcao/pendencias-$it.json") }.filter { it.exists() }.forEach {
            assertFalse(Regex("""(CLI|FOR|C|F)\d{5,}|CardCode|CardName""").containsMatchIn(it.inputStream.reader().readText()))
        }
        producao.itens.forEach { assertTrue(it.codigoMarca.length <= 50) }
    }

    @Test
    fun `nenhuma correcao lanca ganho`() {
        listOf(producao, CatalogoCorrecoes("HOMOLOG")).flatMap { it.itens }.flatMap { PlanejadorCorrecao.planejar(it).operacoes }
            .de<OperacaoCorrecao.Lancar>().flatMap { it.linhas }.filter { !it.parceiro }.forEach {
                assertEquals(PlanejadorCorrecao.CONTA_PERDA, it.conta)
                assertEquals(0, it.credito.signum())
            }
        fun linhas(conta: String) = listOf(LinhaCorrecao("1.1.2.001.00001", true, BigDecimal("0.02"), BigDecimal.ZERO),
            LinhaCorrecao(conta, false, BigDecimal.ZERO, BigDecimal("0.02")))
        listOf("4.1.1.001.00001", PlanejadorCorrecao.CONTA_PERDA).forEach { conta ->
            assertThrows<IllegalArgumentException> { OperacaoCorrecao.Lancar("AROU", "Sobra", "1", linhas(conta)) }
        }
    }

    @Test
    fun `contemNota responde pelo DocEntry da nota, so na empresa da lista`() {
        val notas = producao.itens.flatMap { it.esperado.documentos("NOTA") }
        assertEquals(87, notas.map { it.docEntry }.toSet().size)
        notas.forEach { assertTrue(producao.contemNota(it.docEntry), it.docNum) }
        assertTrue(producao.contemNota(286813))
        assertFalse(producao.contemNota(77010), "DocNum nao vale")
        assertFalse(producao.contemNota(item("A4-5838").adiantamentos.single()), "adiantamento nao e nota")
    }

    @Test
    fun `catalogo e a lista que as rotinas automaticas consultam e falha fechado`() {
        val lista: ListaCorrecaoPendencias = ContratosEmCorrecao(producao, mock(), mock())
        val devolucoes = producao.itens.flatMap { it.esperado.documentos("ORIN") }
        assertEquals(43, devolucoes.map { it.docEntry }.toSet().size)
        devolucoes.forEach { assertTrue(lista.contemDevolucao(it.docEntry), it.docNum) }
        assertTrue(lista.contemDevolucao(110944), "devolucao avulsa")
        assertFalse(lista.contemDevolucao(2638), "DocNum nao vale")
        assertFalse(lista.contemDevolucao(286813), "nota nao e devolucao")
        assertThrows<java.io.IOException> { CatalogoCorrecoes.carregar("correcao/nao-existe.json", "SBOGRUPOROVEMA") }
    }

    @Test
    fun `contrato da lista ou a espera de decisao fica fora das rotinas`() {
        val homolog = CatalogoCorrecoes("HOMOLOG")
        listOf(producao, homolog).forEach { catalogo ->
            (catalogo.itens.map { it.contrato } + catalogo.excluidos.map { it.contrato }).forEach { assertTrue(catalogo.contemContrato(it), "$it") }
            assertFalse(catalogo.contemContrato(1))
        }
        assertEquals(49, producao.excluidos.size)
        assertEquals(48, homolog.excluidos.size, "717 e 700 nao existem na HOMOLOG")
        listOf(177, 342, 658, 369, 132, 29, 700, 474, 415, 717, 22, 25, 661).forEach { assertTrue(producao.contemContrato(it), "$it") }
        listOf(277967, 278752, 120465).forEach { assertTrue(producao.contemNota(it), "$it") }
        assertTrue(producao.contemDevolucao(339578))
        assertFalse(homolog.contemContrato(717))
        val notasCorrigidas = producao.itens.flatMap { it.notas }
        producao.excluidos.filter { it.resolvidoPor == null }.flatMap { it.documentos }.filter { it.tipo == "NOTA" }.forEach { assertFalse(it.docEntry in notasCorrigidas, it.docNum) }
    }

    @Test
    fun `arquivo ausente ou de outra empresa lanca erro em toda consulta`() {
        listOf("correcao/nao-existe.json", "correcao/pendencias-homolog.json", "application.properties").forEach { arquivo ->
            val catalogo = object : CatalogoCorrecoes("SBOGRUPOROVEMA") {
                override val arquivos = mapOf("SBOGRUPOROVEMA" to arquivo)
            }
            repeat(2) {
                assertThrows<Exception> { catalogo.contemContrato(1) }
                assertThrows<Exception> { catalogo.contemNota(1) }
                assertThrows<Exception> { catalogo.contemDevolucao(1) }
            }
        }
    }

    @Test
    fun `arquivo de outra empresa e recusado`() {
        assertThrows<IllegalStateException> { CatalogoCorrecoes.carregar("correcao/pendencias-producao.json", "HOMOLOG") }
    }

    @Test
    fun `empresa em branco ou desconhecida lanca e a grafia da empresa nao esvazia a lista`() {
        listOf("", " ", "OUTRA", "SBOGRUPOROVEMA2").forEach { empresa ->
            val erro = assertThrows<IllegalStateException> { CatalogoCorrecoes(empresa).itens }
            assertTrue("'$empresa'" in erro.message!!, erro.message)
            assertThrows<IllegalStateException> { CatalogoCorrecoes(empresa).excluidos }
            assertThrows<IllegalStateException> { CatalogoCorrecoes(empresa).contemDevolucao(1) }
            assertThrows<IllegalStateException> { CatalogoCorrecoes(empresa).contemContrato(177) }
            assertThrows<IllegalStateException> { CatalogoCorrecoes(empresa).contemNota(1) }
        }
        listOf("sbogruporovema", " SBOGRUPOROVEMA ").forEach { assertTrue(CatalogoCorrecoes(it).contemContrato(177), it) }
    }

    @Test
    fun `so a devolucao parcial de nota apropriada depende da TN 7 nova`() {
        assertEquals(setOf("C1-68037", "C1-75259"), producao.itens.filter { PlanejadorCorrecao.planejar(it).exigeTn7Liquida }.map { it.id }.toSet())
    }

    @Test
    fun `devolucao parcial cancela a apropriacao e reapropria o que ficou`() {
        val plano = PlanejadorCorrecao.planejar(item("C1-68037"))
        assertEquals(listOf(OperacaoCorrecao.CancelarConciliacao(508715)), plano.operacoes.de<OperacaoCorrecao.CancelarConciliacao>())
        assertEquals(273682, plano.operacoes.de<OperacaoCorrecao.CancelarApropriacao>().single().docEntry)
        assertEquals(OperacaoCorrecao.MudarCodigo(1381157, "VFET"), plano.operacoes.de<OperacaoCorrecao.MudarCodigo>().single())
        val vfdv = plano.operacoes.de<OperacaoCorrecao.Lancar>().single()
        assertEquals("2799", vfdv.referencia)
        assertEquals("Reclassificação Devolução venda futura [394]. NF Num 2799", vfdv.memo)
        assertEquals(listOf(LinhaCorrecao("2.1.2.001.00004", true, BigDecimal.ZERO, BigDecimal("1582.53")),
            LinhaCorrecao("1.1.2.001.00001", true, BigDecimal("1582.53"), BigDecimal.ZERO)), vfdv.linhas)
        assertEquals(Conclusao.FECHAR_DEVOLUCAO, plano.conclusao)
        assertTrue(plano.passosConclusao.any { "R$ 1.294,79" in it && "Reapropriar" in it })
    }

    @Test
    fun `devolucao que ja tem VFDV nao lanca outro`() {
        assertEquals(emptyList<OperacaoCorrecao.Lancar>(), operacoes("C1-75259").de<OperacaoCorrecao.Lancar>())
        assertEquals(emptyList<OperacaoCorrecao.Lancar>(), operacoes("C2-75573").de<OperacaoCorrecao.Lancar>())
        assertEquals(1, operacoes("C2-65456").de<OperacaoCorrecao.Lancar>().size)
    }

    /** Era a C2-68351, tirada da lista por decisao do usuario; a receita continua valendo. */
    @Test
    fun `nota ja conciliada so recebe a marca`() {
        val base = item("C2-75573")
        val zero = BigDecimal.ZERO
        val plano = PlanejadorCorrecao.planejar(base.copy(esperado = base.esperado.copy(
            documentos = base.esperado.documentos.map { if (it.tipo == "NOTA") it.copy(marca = "0") else it },
            partidas = base.esperado.partidas.map { it.copy(abertoDebito = zero, abertoCredito = zero) })))
        assertEquals(1, plano.operacoes.size)
        assertTrue(plano.operacoes.single() is OperacaoCorrecao.MarcarNotaDevolvida)
        assertEquals(emptyList<String>(), plano.passosConclusao)
    }

    @Test
    fun `recredito antigo so concilia`() {
        val com = operacoes("C4-62395")
        assertEquals(listOf(false, true), com.map { (it as OperacaoCorrecao.Conciliar).porConta })
        // 2026-12-28: o lado do cliente foi conciliado a mao no SAP; so falta a conta
        listOf("C1-73782", "C4-62394", "C4-61534", "C4-62533", "C4-64712", "C4-65272", "C4-67718", "C4-68002").forEach { id -> assertEquals(listOf(true), operacoes(id).map { (it as OperacaoCorrecao.Conciliar).porConta }) }
    }

    @Test
    fun `devolucao com recredito antigo nunca cancela a apropriacao`() {
        assertThrows<IllegalArgumentException> { PlanejadorCorrecao.planejar(item("C4-62395").copy(classe = DEVOLUCAO_APROPRIADA)) }
    }

    @Test
    fun `duplicidade desfaz so a apropriacao repetida`() {
        val operacoes = operacoes("C5-72733")
        assertEquals(249758, operacoes.de<OperacaoCorrecao.CancelarApropriacao>().single().docEntry)
        assertEquals(474964, operacoes.de<OperacaoCorrecao.CancelarConciliacao>().single().numero)
        assertEquals(OperacaoCorrecao.MudarCodigo(1491668, "AROU"), operacoes.de<OperacaoCorrecao.MudarCodigo>().single())
        assertTrue(operacoes.de<OperacaoCorrecao.Lancar>().single().linhas.all { it.parceiro })
        assertThrows<IllegalArgumentException> { PlanejadorCorrecao.planejar(item("C5-72733").copy(manter = null)) }
    }

    @Test
    fun `devolucao avulsa vincula, marca e estorna a reclassificacao no mesmo lote`() {
        val operacoes = operacoes("C8-68403")
        assertEquals(OperacaoCorrecao.VincularDevolucao(110944, "2638", 414), operacoes.first())
        val vfdv = operacoes.de<OperacaoCorrecao.Lancar>().single()
        assertEquals("Reclassificação Devolução venda futura [414]. NF Num 2638", vfdv.memo)
        val outroContrato = item("C8-68403").let { i -> i.copy(esperado = i.esperado.copy(documentos = i.esperado.documentos.map {
            if (it.tipo == "ORIN") it.copy(contrato = 9) else it })) }
        assertThrows<IllegalArgumentException> { PlanejadorCorrecao.planejar(outroContrato) }
    }

    @Test
    fun `nota ja marcada nao recebe PATCH`() {
        assertEquals(0, operacoes("C3-60689").de<OperacaoCorrecao.MarcarNotaDevolvida>().size)
        assertEquals(1, operacoes("C1-68037").de<OperacaoCorrecao.MarcarNotaDevolvida>().size)
    }

    @Test
    fun `devolucao de nota sem valor so sai da fila`() {
        assertEquals(listOf(OperacaoCorrecao.LiberarDevolucao(374500, "3231"), OperacaoCorrecao.MarcarNotaDevolvida(286813, "77010")),
            operacoes("C13-77010"))
    }

    @Test
    fun `nota reentregue so e apropriada depois das outras correcoes do contrato`() {
        val reentregues = producao.itens.filter { it.depoisDe.isNotEmpty() && it.classe == ENTREGA_SEM_APROPRIACAO }
        assertEquals(mapOf("C7-70171" to 394, "C7-71874" to 200, "C7-72253" to 161, "C7-71960" to 131,
            "C7-71949" to 174, "C7-71887" to 169, "C7-71869" to 263), reentregues.associate { it.id to it.contrato })
        assertEquals(BigDecimal("286153.66"), reentregues.map { it.valor }.total())
        reentregues.forEach { r ->
            assertEquals(producao.itens.filter { it.contrato == r.contrato && it.id != r.id }.map { it.id }.toSet(), r.depoisDe.toSet())
            val plano = PlanejadorCorrecao.planejar(r)
            assertEquals(Conclusao.APROPRIAR, plano.conclusao)
            assertTrue(plano.passos.first().startsWith("Só depois de aplicar ${r.depoisDe.first()}"))
        }
    }

    @Test
    fun `centavos do contrato 134 esperam as devolucoes que liberam o adiantamento`() {
        val outros = producao.itens.filter { it.depoisDe.isNotEmpty() && it.classe != ENTREGA_SEM_APROPRIACAO }
        assertEquals(mapOf("A1-71962" to setOf("C3-60680", "C3-61617", "C3-62186", "C3-63135")), outros.associate { it.id to it.depoisDe.toSet() })
        assertEquals(outros.single().depoisDe.toSet(), producao.itens.filter { it.contrato == 134 && it.id != "A1-71962" }.map { it.id }.toSet())
    }

    @Test
    fun `resolvidas a mao no SAP saem da lista e o contrato 93 volta para as rotinas`() {
        listOf("C2-59050", "C2-65576").forEach { assertEquals(null, producao.buscar(it), it) }
        assertFalse(producao.contemContrato(93))
        assertTrue(producao.contemContrato(177), "tem outras correcoes e espera decisao")
    }

    @Test
    fun `centavo que falta no adiantamento 4605 vira perda e so as correcoes seguram o contrato 415`() {
        val item = item("A3-4605")
        val lancamento = operacoes("A3-4605").single() as OperacaoCorrecao.Lancar
        assertEquals("AROU" to "4605", lancamento.codigo to lancamento.referencia)
        assertEquals(listOf(Triple(PlanejadorCorrecao.CONTA_PERDA, BigDecimal("0.01"), BigDecimal.ZERO), Triple("1.1.2.001.00001", BigDecimal.ZERO, BigDecimal("0.01"))),
            lancamento.linhas.map { Triple(it.conta, it.debito, it.credito) })
        assertEquals(Conclusao.CONCILIAR_ESTORNO, PlanejadorCorrecao.planejar(item).conclusao)
        assertEquals(listOf("A3-4605"), producao.itens.filter { it.contrato == 415 }.map { it.id })
        assertTrue(producao.excluidos.none { it.contrato == 415 } && producao.contemContrato(415))
    }

    @Test
    fun `entrega cancelada devolve o adiantamento e estorna a reclassificacao com data de hoje`() {
        val itens = producao.itens.filter { it.classe == ENTREGA_CANCELADA_APROPRIADA }
        assertEquals(mapOf("C15-67230" to 322, "C15-72376" to 390, "C15-69505" to 458, "C15-75975" to 699), itens.associate { it.id to it.contrato })
        assertEquals(BigDecimal("25409.31"), itens.map { it.valor }.total())
        assertTrue(producao.contemNota(150893), "a nota cancelada tambem fica protegida")

        val (cancelar, sair, lancar) = operacoes("C15-67230")
        assertEquals(OperacaoCorrecao.CancelarConciliacao(356985), cancelar)
        assertEquals(OperacaoCorrecao.CancelarApropriacao(150928, "67248", item("C15-67230").valor), sair)
        lancar as OperacaoCorrecao.Lancar
        assertEquals("AROU" to "67230", lancar.codigo to lancar.referencia)
        assertEquals(listOf(Triple("1.1.2.001.00001", BigDecimal("1590.00"), BigDecimal.ZERO), Triple("2.1.2.001.00004", BigDecimal.ZERO, BigDecimal("1590.00"))),
            lancar.linhas.map { Triple(it.conta, it.debito, it.credito) })
        listOf("C15-67230", "C15-72376", "C15-69505").forEach {
            assertEquals(3, operacoes(it).size)
            assertEquals(Conclusao.CONCILIAR_ESTORNO, PlanejadorCorrecao.planejar(item(it)).conclusao)
        }
    }

    @Test
    fun `reclassificacao ja estornada, so a apropriacao da entrega cancelada sai`() {
        assertEquals(listOf(OperacaoCorrecao.CancelarApropriacao(276307, "75976", item("C15-75975").valor)), operacoes("C15-75975"))
        assertEquals(Conclusao.NENHUMA, PlanejadorCorrecao.planejar(item("C15-75975")).conclusao)
    }

    @Test
    fun `reclassificacao de entrega cancelada so se concilia com ela mesma`() {
        val itens = producao.itens.filter { it.classe == ENTREGA_CANCELADA_RECLASSIFICADA }
        assertEquals(mapOf("C16-67842" to 355, "C16-72113" to 531, "C16-72396" to 546, "C16-74166" to 614, "C16-76079" to 650, "C16-77013" to 723),
            itens.associate { it.id to it.contrato })
        assertEquals(BigDecimal("69886.87"), itens.map { it.valor }.total())
        itens.forEach { item ->
            val vfet = item.esperado.documentos("VFET").single().transId
            val op = operacoes(item.id).single() as OperacaoCorrecao.Conciliar
            assertEquals(listOf(vfet, vfet), (op.debitos + op.creditos).map { it.transId })
            assertEquals(Conclusao.NENHUMA, PlanejadorCorrecao.planejar(item).conclusao)
        }
        val foto = itens.first().esperado
        listOf(foto.copy(documentos = foto.documentos + DocumentoFoto("APROPRIACAO", 1, "1", 1, itens.first().valor)),
            foto.copy(documentos = foto.documentos.map { if (it.tipo == "NOTA_CANCELADA") it.copy(tipo = "NOTA") else it }),
            foto.copy(partidas = foto.partidas.map { if (it.abertoCredito.signum() > 0) it.copy(abertoCredito = BigDecimal.ONE) else it }),
        ).forEach { errada -> assertThrows<IllegalArgumentException> { PlanejadorCorrecao.planejar(itens.first().copy(esperado = errada)) } }
    }

    @Test
    fun `contratos que o usuario mandou deixar como estao`() {
        listOf(producao, CatalogoCorrecoes("HOMOLOG")).forEach { lista ->
            assertEquals(setOf(369, 474, 177), lista.excluidos.filter { it.manterStatus }.map { it.contrato }.toSet())
            assertTrue(lista.itens.none { it.contrato == 369 || it.contrato == 474 })
            assertTrue(lista.itens.none { it.classe == STATUS_CONTRATO && lista.mantemStatus(it.contrato) })
            assertTrue(lista.itens.any { it.id == "C12-585" } && !lista.mantemStatus(585), "tem 10 de 12 entregues")
        }
        listOf(151879, 250516).forEach { assertTrue(producao.contemNota(it)) }
    }

    @Test
    fun `entrega cancelada fora do formato nao e planejada`() {
        val item = item("C15-67230")
        val foto = item.esperado
        listOf(
            foto.copy(documentos = foto.documentos.map { if (it.tipo == "NOTA_CANCELADA") it.copy(tipo = "NOTA") else it }),
            foto.copy(documentos = foto.documentos + DocumentoFoto("ORIN", 1, "1", 1, item.valor)),
            foto.copy(documentos = foto.documentos.map { if (it.tipo == "SAQUE") it.copy(valor = BigDecimal("1589.99")) else it }),
            // o credito do cliente ja foi usado
            foto.copy(partidas = foto.partidas.map { if (it.abertoCredito.signum() > 0) it.copy(abertoCredito = BigDecimal.ONE) else it }),
            // sem VFEC ativo, a apropriacao tem de estar em aberto: conciliada com outra coisa, cancelar desfaria a outra
            foto.copy(documentos = foto.documentos.filter { it.tipo != "VFEC" }),
        ).forEach { errada -> assertThrows<IllegalArgumentException> { PlanejadorCorrecao.planejar(item.copy(esperado = errada)) } }
    }

    @Test
    fun `centavos tem teto fixo`() {
        producao.itens.filter { it.classe.centavos }.forEach { assertTrue(it.valor <= BigDecimal("0.10")) }
        val erro = assertThrows<IllegalArgumentException> { PlanejadorCorrecao.planejar(item("A1-72805").copy(valor = BigDecimal("0.11"))) }
        assertTrue("limite" in erro.message!!)
        PlanejadorCorrecao.planejar(item("A1-72805").copy(valor = BigDecimal("0.10")))
    }

    @Test
    fun `lista com valor que nao fecha e recusada`() {
        assertThrows<IllegalArgumentException> { PlanejadorCorrecao.planejar(item("C3-60689").copy(valor = BigDecimal("1.00"))) }
        val foto = item("C3-60689").esperado
        val menor = foto.copy(partidas = foto.partidas.map { if (it.abertoCredito.signum() > 0) it.copy(abertoCredito = BigDecimal.ONE) else it })
        assertThrows<IllegalArgumentException> { PlanejadorCorrecao.planejar(item("C3-60689").copy(esperado = menor)) }
        val conciliacaoMaior = foto.copy(conciliacoes = foto.conciliacoes.map { it.copy(partidas = it.partidas + "1/0") })
        assertThrows<IllegalArgumentException> { PlanejadorCorrecao.planejar(item("C3-60689").copy(esperado = conciliacaoMaior)) }
    }

    @Test
    fun `diferenca aponta documento valor saldo e conciliacao`() {
        val foto = item("C3-60689").esperado
        assertEquals(emptyList<String>(), foto.diferencas(foto.copy(documentos = foto.documentos.reversed(), partidas = foto.partidas.reversed())))
        assertEquals(emptyList<String>(), foto.diferencas(foto.copy(documentos = foto.documentos.map { it.copy(valor = it.valor.setScale(6)) })))
        assertTrue("não era esperado" in foto.diferencas(foto.copy(documentos = foto.documentos + DocumentoFoto("ORIN", 1, "1", 1, BigDecimal.ONE))).single())
        assertTrue("não foi encontrado" in foto.diferencas(foto.copy(documentos = foto.documentos.drop(1))).single())
        assertTrue("mudou" in foto.diferencas(foto.copy(partidas = foto.partidas.mapIndexed { i, p ->
            if (i == 0) p.copy(abertoDebito = p.abertoDebito + BigDecimal("0.01")) else p })).single())
        assertEquals(foto.conciliacoes.size, foto.diferencas(foto.copy(conciliacoes = emptyList())).size)
        val contrato = item("C12-585").esperado
        assertTrue("Situação" in contrato.diferencas(contrato.copy(statusContrato = "aberto")).single())
    }
}
