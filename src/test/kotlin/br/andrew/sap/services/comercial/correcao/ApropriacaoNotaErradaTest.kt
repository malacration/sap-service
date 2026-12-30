package br.andrew.sap.services.comercial.correcao

import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.sap.documents.base.adiantamento.DownPaymentsToDraw
import br.andrew.sap.model.self.vendafutura.EventoContrato
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchResponse
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.ApropriacaoAtiva
import br.andrew.sap.services.comercial.ApropriacaoVendaFuturaService
import br.andrew.sap.services.comercial.SituacaoRecusadaException
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.comercial.devolucao.ConciliacaoDevolucaoEntregaService
import br.andrew.sap.services.comercial.devolucao.v2.AcoesDevolucaoServiceLayer
import br.andrew.sap.services.comercial.devolucao.v2.ApropriacaoDevolucaoService
import br.andrew.sap.services.comercial.devolucao.v2.ResultadoRedutora
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.QueryResponse
import br.andrew.sap.services.rastreio.EventoContratoService
import br.andrew.sap.services.rastreio.HistoricoContratoService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.*
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate
import java.math.BigDecimal

/** Contrato 22 com a forma real da producao (lida em 2026-12-29): a etapa no cliente SAP vem antes, no mesmo dia. */
class ApropriacaoNotaErradaTest {
    private val hoje = "2026-12-29"
    private val catalogo = object : CatalogoCorrecoes("SBOGRUPOROVEMA") {
        override val arquivos = mapOf("SBOGRUPOROVEMA" to "correcao/contrato-22-producao.json")
    }
    private val item = catalogo.itens.single()
    private val consulta = mock<CorrecaoPendenciaConsulta>()
    private val batch = mock<BatchService>()
    private val invoices = mock<InvoiceService>()
    private val redutora = mock<ApropriacaoDevolucaoService>()
    private val apropriacao = mock<ApropriacaoVendaFuturaService>()
    private val eventos = mock<EventoContratoService>()
    private val historico = HistoricoContratoService(eventos).also { it.executor = java.util.concurrent.Executor { r -> r.run() } }
    private val acoes = mock<AcoesDevolucaoServiceLayer>().also {
        whenever(it.cancelarConciliacao).doReturn(mock()); whenever(it.cancelarNotaComData).doReturn(mock())
    }
    private val admin = User("1", "Fulano", UserOriginEnum.EmployeesInfo, "f", "", "", listOf(), listOf("admin"))
    private val lotes = mutableListOf<BatchList>()
    private val codigos = mutableSetOf<String>()

    private val antes = PassoCliente(306191, 1267921, hoje, emptyList(), emptyList(), "2025-12-01", "2026-12", "2026-01-01", "2035-12-31")
    private val cancelada = antes.copy(cancelamentos = listOf(hoje), estornos = listOf(1538500 to hoje), inicioVencimentos = "2025-12-01")
    private val contas = listOf("1.1.2.001.00001", "2.1.2.001.00001", "2.1.2.001.00004")
    private var foto = item.esperado.copy(passoCliente = antes)

    private fun depoisDoCliente(passo: PassoCliente? = cancelada) = PlanejadorCorrecao.depoisDoCliente(item).copy(passoCliente = passo)

    /** Lote gravado: a 57870 sai, a apropriacao nova entra com credito em aberto; [conciliada] fecha a redutora. */
    private fun depoisDoLote(conciliada: Boolean, valor: String = "3780", efeito: Map<String, BigDecimal> = contas.associateWith { BigDecimal.ZERO }): Foto {
        val v = BigDecimal(valor); val zero = BigDecimal.ZERO
        val base = depoisDoCliente(cancelada.copy(lancamentos = setOf(1538500, 1538521, 1538522), efeito = efeito))
        return base.copy(
            documentos = base.documentos.filterNot { it.docEntry == 127160 || (it.tipo == "SAQUE" && it.transId == 127160) } +
                DocumentoFoto("APROPRIACAO", 275741, "76107", 1538522, v) + DocumentoFoto("SAQUE", 6515, "2796", 275741, v, 22),
            partidas = base.partidas.map { if (it.transId == 1267919 || (conciliada && it.transId == 1237576)) it.copy(abertoDebito = zero, abertoCredito = zero) else it } +
                PartidaFoto(1538522, 0, "2.1.2.001.00004", true, zero, v, zero, if (conciliada) zero else v))
    }

    @BeforeEach
    fun preparar() {
        whenever(consulta.periodo()).doReturn(PeriodoHoje(hoje, true))
        whenever(consulta.marcas(any())).doAnswer { c -> c.getArgument<List<CorrecaoPendencia>>(0)
            .associate { it.id to MarcaCorrecao(it.codigoMarca in codigos, emptyList(), it.codigoConclusao in codigos) } }
        whenever(consulta.fotos(any(), any())).doAnswer { c -> c.getArgument<List<CorrecaoPendencia>>(0).associate { it.id to foto } }
        whenever(eventos.save(any())).doAnswer { codigos += it.getArgument<EventoContrato>(0).Code; OData() }
        whenever(batch.run(any<BatchList>())).doAnswer {
            lotes += it.getArgument<BatchList>(0)
            codigos += (lotes.last().last().payload as EventoContrato).Code
            foto = depoisDoLote(conciliada = false)
            emptyList<BatchResponse>()
        }
        val nota = Invoice("CLIENTE", null, listOf(), "11").also { it.docEntry = 122794; it.docNum = "55295"; it.U_venda_futura = 22; it.DocTotal = "3780.00" }
        whenever(invoices.getById(122794)).doReturn(OData(linkedMapOf("value" to OData().mapper.writeValueAsString(nota))))
        whenever(apropriacao.montarApropriacao(any(), anyOrNull(), any(), anyOrNull(), anyOrNull())).doAnswer {
            Invoice("CLIENTE", null, listOf(), "11").also { n -> n.U_TX_DocEntryRef = 122794; n.downPaymentsToDraw = it.getArgument(2) }
        }
        whenever(apropriacao.apropriacoesAtivas(any())).doReturn(listOf(ApropriacaoAtiva("275741", "76107", BigDecimal("3780"))))
        whenever(redutora.fecharRedutora(any(), any(), any(), any(), any(), any(), any())).doAnswer { foto = depoisDoLote(conciliada = true); ResultadoRedutora() }
    }

    private fun service(habilitada: Boolean = true) = CorrecaoPendenciaService(catalogo, consulta,
        TravaContratoVendaFutura(mock<ObjectProvider<StringRedisTemplate>>(), true), batch, invoices, mock(), mock(), mock(), acoes,
        mock<ConciliacaoDevolucaoEntregaService>(), redutora, mock(), mock(), eventos, historico, apropriacao, mock(), mock(), mock(),
        "5.1.1.010.00003", habilitada, true)

    private fun previa() = service().previa().itens.single()
    private fun nadaGravado() { verify(batch, never()).run(any<BatchList>()); assertEquals(emptySet<String>(), codigos) }

    @Test
    fun `antes do cancelamento no cliente a previa diz o que fazer e nada e aplicado`() {
        val previa = previa()
        assertEquals(SituacaoCorrecao.AGUARDANDO, previa.situacao)
        assertEquals("NF 55295", previa.documento)
        assertEquals(7, previa.passos.size, previa.passos.toString())
        assertTrue("2026-12, hoje de 01/01/2026 a 31/12/2035, para incluir 01/12/2025" in previa.passos[0], previa.passos[0])
        assertTrue("cancelar a conciliação 306191" in previa.passos[1] && "29/12/2026" in previa.passos[1], previa.passos[1])
        assertTrue("57870" in previa.passos[3] && "2796 na NF 55295" in previa.passos[4], previa.passos.toString())
        assertEquals(1, previa.aguarda.size)

        val erro = assertThrows<CorrecaoDivergenteException> { service().aplicar(item.id, admin) }
        assertTrue("nada foi gravado" in erro.message!! && "306191" in erro.message!!, erro.message)
        nadaGravado()
    }

    @Test
    fun `com os vencimentos ja ajustados a previa nao pede a contabilidade`() {
        foto = foto.copy(passoCliente = antes.copy(inicioVencimentos = "2025-12-01"))
        previa().let { assertEquals(SituacaoCorrecao.AGUARDANDO, it.situacao); assertTrue(it.passos.none { p -> "contabilidade" in p }) }
        foto = foto.copy(passoCliente = antes.copy(inicioVencimentos = "2025-12-02"))
        assertTrue("contabilidade" in previa().passos.first())
    }

    @Test
    fun `cancelamento de outro dia, sem estorno ou com estorno repetido ou de outra data nao aplica nem vira feito a mao`() {
        listOf(cancelada.copy(cancelamentos = listOf("2026-12-28")), cancelada.copy(cancelamentos = emptyList()),
            cancelada.copy(estornos = emptyList()), cancelada.copy(estornos = listOf(1 to hoje, 2 to hoje)),
            cancelada.copy(estornos = listOf(1 to "2025-12-01"))).forEach { passo ->
            foto = depoisDoCliente(passo)
            assertEquals(SituacaoCorrecao.DIVERGENTE, previa().situacao, "$passo")
            assertEquals(1, previa().divergencias.size, previa().divergencias.toString())
            assertThrows<CorrecaoDivergenteException> { service().aplicar(item.id, admin) }
            assertEquals(AndamentoCorrecao.PENDENTE, service().andamentoSemGravar(listOf(item)).getValue(item.id))
        }
        nadaGravado()
    }

    @Test
    fun `sem ler a etapa do cliente ou com outra mudanca no SAP recusa`() {
        val fotos = listOf(item.esperado, depoisDoCliente(null),
            depoisDoCliente().let { it.copy(documentos = it.documentos + DocumentoFoto("ORIN", 5, "5", 5, BigDecimal.ONE, 22)) },
            depoisDoCliente().let { it.copy(partidas = it.partidas.map { p -> if (p.transId == 1267919 && p.parceiro) p.copy(abertoCredito = BigDecimal("3000")) else p }) },
            foto.copy(documentos = foto.documentos.drop(1)))
        fotos.forEach {
            foto = it
            assertEquals(SituacaoCorrecao.DIVERGENTE, previa().situacao)
            assertTrue(previa().divergencias.isNotEmpty())
            assertThrows<CorrecaoDivergenteException> { service().aplicar(item.id, admin) }
            assertEquals(AndamentoCorrecao.PENDENTE, service().andamentoSemGravar(listOf(item)).getValue(item.id), "pela metade nao e feita a mao")
        }
        nadaGravado()
    }

    @Test
    fun `so o estado final, feito a mao no SAP, pode ser aceito por um admin`() {
        foto = depoisDoLote(conciliada = false)
        assertEquals(AndamentoCorrecao.PENDENTE, service().andamentoSemGravar(listOf(item)).getValue(item.id))
        foto = depoisDoLote(conciliada = true)
        assertEquals(AndamentoCorrecao.SEM_MARCA, service().andamentoSemGravar(listOf(item)).getValue(item.id))
    }

    @Test
    fun `nao pede a etapa manual quando a correcao nao pode ser aplicada em seguida`() {
        fun confere(motivo: String, servico: CorrecaoPendenciaService = service()) = servico.previa().itens.single().let {
            assertEquals(SituacaoCorrecao.AGUARDANDO, it.situacao)
            assertTrue(motivo in it.passos.first() && it.passos.none { p -> "306191" in p && "cliente SAP" in p }, it.passos.toString())
            assertEquals(listOf("a etapa manual no SAP, que ainda não pode ser feita"), it.aguarda)
        }
        confere("desligada", service(false))
        foto = foto.copy(passoCliente = antes.copy(filialBloqueada = true)); confere("filial está bloqueado")
        foto = foto.copy(passoCliente = antes.copy(hoje = "2026-12-31")); confere("31/12")
        assertTrue("Não começar hoje" in assertThrows<CorrecaoDivergenteException> { service().aplicar(item.id, admin) }.message!!)
        foto = foto.copy(passoCliente = antes)
        whenever(consulta.periodo()).doReturn(PeriodoHoje(hoje, false)); confere("não pode ser aplicada agora")
        assertFalse("306191" in assertThrows<IllegalStateException> { service().aplicar(item.id, admin) }.message!!)
        nadaGravado()
    }

    @Test
    fun `dia que vira, ultimo dia do ano ou filial bloqueada recusam o lote`() {
        foto = depoisDoCliente()
        whenever(consulta.periodo()).doReturn(PeriodoHoje("2026-12-30", true))
        assertTrue("O dia virou" in assertThrows<CorrecaoDivergenteException> { service().aplicar(item.id, admin) }.message!!)
        val fim = "2026-12-31"
        whenever(consulta.periodo()).doReturn(PeriodoHoje(fim, true))
        listOf(cancelada.copy(filialBloqueada = true), cancelada.copy(hoje = fim, cancelamentos = listOf(fim), estornos = listOf(1538500 to fim))).forEach {
            foto = depoisDoCliente(it)
            assertTrue("não pode ser aplicada" in assertThrows<CorrecaoDivergenteException> { service().aplicar(item.id, admin) }.message!!)
            assertEquals(AndamentoCorrecao.PENDENTE, service().andamentoSemGravar(listOf(item)).getValue(item.id))
        }
        nadaGravado()
    }

    @Test
    fun `feita a etapa do cliente aplica num lote so, concilia e conclui`() {
        foto = depoisDoCliente()
        assertEquals(SituacaoCorrecao.PRONTA, previa().situacao)
        assertEquals(4, previa().passos.size)

        val resultado = service().aplicar(item.id, admin)

        val lote = lotes.single().map { it.payload }
        assertEquals(3, lote.size)
        assertEquals(AcoesDevolucaoServiceLayer.corpoCancelarNota(127160, hoje), lote[0])
        val nova = lote[1] as Invoice
        assertEquals(listOf(122794, hoje, hoje), listOf(nova.U_TX_DocEntryRef, nova.docDate, nova.DocDueDate))
        val saque: DownPaymentsToDraw = nova.downPaymentsToDraw!!.single()
        assertEquals(6515, saque.docEntry)
        assertEquals(0, saque.grossAmountToDraw!!.compareTo(BigDecimal("3780")))
        assertEquals("CORRECAO-C13-55295-C22", (lote[2] as EventoContrato).Code)
        verify(redutora).fecharRedutora(any(), eq(1237576), any(), eq(emptyList()), any(), any(), any())
        assertEquals(setOf("CORRECAO-C13-55295-C22", "CORRECAO-OK-C13-55295-C22"), codigos)
        assertEquals(listOf("APROPRIACAO_CANCELADA" to 127160, "APROPRIACAO" to 275741), resultado.documentos.map { it.tipo to it.docEntry })

        service().aplicar(item.id, admin)
        assertEquals(1, lotes.size)
    }

    @Test
    fun `parou antes da conciliacao continua dela, mesmo em outro dia`() {
        foto = depoisDoCliente()
        whenever(redutora.fecharRedutora(any(), any(), any(), any(), any(), any(), any())).doThrow(IllegalStateException("SAP fora"))
            .doAnswer { foto = depoisDoLote(conciliada = true).let { it.copy(passoCliente = it.passoCliente!!.copy(hoje = "2026-12-30")) }; ResultadoRedutora() }
        assertEquals("GRAVADO_PARCIAL", assertThrows<CorrecaoIncompletaException> { service().aplicar(item.id, admin) }.codigo)

        foto = foto.copy(passoCliente = foto.passoCliente!!.copy(hoje = "2026-12-30"))
        previa().let { assertEquals(SituacaoCorrecao.INCOMPLETA, it.situacao); assertEquals(2, it.divergencias.size, it.divergencias.toString()) }
        service().aplicar(item.id, admin)
        assertEquals(1, lotes.size)
        assertEquals(SituacaoCorrecao.APLICADA, previa().situacao)
    }

    @Test
    fun `sem a apropriacao do lote a conclusao para em vez de fazer outra`() {
        foto = depoisDoLote(conciliada = false); codigos += item.codigoMarca
        whenever(apropriacao.apropriacoesAtivas(any())).doReturn(emptyList())
        assertThrows<CorrecaoIncompletaException> { service().aplicar(item.id, admin) }
        verify(redutora, never()).fecharRedutora(any(), any(), any(), any(), any(), any(), any())
    }

    @Test
    fun `lancamentos que nao se anulam ou usam outra conta nao concluem`() {
        codigos += item.codigoMarca
        val zero = contas.associateWith { BigDecimal.ZERO }
        listOf(depoisDoLote(true, efeito = zero + ("3.1.1.001.00001" to BigDecimal.ZERO)), depoisDoLote(true, efeito = zero + (contas[0] to BigDecimal("0.01"))),
            depoisDoLote(true).let { it.copy(passoCliente = it.passoCliente!!.copy(lancamentos = setOf(1, 2))) }, depoisDoLote(true).copy(passoCliente = null),
            depoisDoLote(true, "3779.99")).forEach {
            foto = it
            assertEquals(SituacaoCorrecao.INCOMPLETA, previa().situacao)
        }
        assertFalse(item.codigoConclusao in codigos)
        foto = depoisDoLote(true)
        assertEquals(SituacaoCorrecao.APLICADA, previa().situacao)
        assertTrue(item.codigoConclusao in codigos)
    }

    @Test
    fun `desligada ou com o lote recusado nada muda`() {
        foto = depoisDoCliente()
        assertTrue("desligada" in assertThrows<IllegalStateException> { service(false).aplicar(item.id, admin) }.message!!)
        whenever(batch.run(any<BatchList>())).doThrow(IllegalStateException("recusado"))
        assertEquals("recusado", assertThrows<IllegalStateException> { service().aplicar(item.id, admin) }.message)
        assertEquals(SituacaoCorrecao.PRONTA, previa().situacao)
        assertEquals(emptySet<String>(), codigos)
    }

    @Test
    fun `contrato fica bloqueado e fora das rotinas ate a correcao terminar, sem decisao escrita`() {
        val servico = service()
        val decisoes = DecisaoContratoService(catalogo, consulta, servico, eventos, historico, batch, mock())
        val bloqueio = BloqueioDecisaoContrato(catalogo, decisoes)
        // uma decisao antiga no historico nao libera
        whenever(consulta.decisoes(any())).doAnswer { c -> c.getArgument<Collection<Int>>(0).associateWith { DecisaoContrato(it, "x", null, null, null) } }
        assertThrows<SituacaoRecusadaException> { bloqueio.exigirLiberado(22) }
        assertTrue(ContratosEmCorrecao(catalogo, servico, decisoes).contemContrato(22))
        decisoes.listar().single().let { assertEquals(false to item.id, it.liberado to it.resolvidoPor) }
        assertTrue(item.id in assertThrows<IllegalArgumentException> { decisoes.registrar(22, "Uma decisão qualquer", admin) }.message!!)

        foto = depoisDoCliente()
        servico.aplicar(item.id, admin)
        bloqueio.exigirLiberado(22)
        val lista = ContratosEmCorrecao(catalogo, servico, decisoes)
        assertFalse(lista.contemContrato(22) || lista.contemNota(120465) || lista.contemNota(122794))
        assertTrue(decisoes.listar().single().liberado)
    }

    @Test
    fun `consulta monta a etapa do cliente com as linhas do SAP`() {
        val odbc = mock<OdbcClient>()
        whenever(odbc.consultar(any(), any(), any())).doAnswer { c ->
            val params = c.getArgument<Map<String, Any?>>(1)
            QueryResponse(rows = if ("transferencia" !in params) emptyList() else {
                assertEquals(mapOf("conciliacao" to 306191, "transferencia" to 1267921, "apropriacao" to 127160, "nota" to 122794), params)
                listOf(mapOf("Tipo" to "HOJE", "Data" to hoje), mapOf("Tipo" to "CANCELAMENTO", "Numero" to 511999, "Data" to hoje),
                    mapOf("Tipo" to "TRANSFERENCIA", "Numero" to 1267921, "Data" to "2025-12-01"), mapOf("Tipo" to "ESTORNO", "Numero" to "1538500", "Data" to hoje),
                    mapOf("Tipo" to "INICIO_VENCIMENTO", "Data" to "2025-12-01", "Nome" to "2026-12"), mapOf("Tipo" to "FIM_VENCIMENTO", "Data" to "2035-12-31", "Nome" to "2026-12"),
                    mapOf("Tipo" to "LANCAMENTO", "Numero" to 1538500), mapOf("Tipo" to "FILIAL_BLOQUEADA", "Numero" to 900), mapOf("Tipo" to "EFEITO", "Nome" to contas[0], "Valor" to "0"))
            })
        }
        val lido = CorrecaoPendenciaConsulta(odbc, contas[2], contas[1], "FIN0000002").fotos(listOf(item)).getValue(item.id).passoCliente
        assertEquals(cancelada.copy(lancamentos = setOf(1538500), efeito = mapOf(contas[0] to BigDecimal("0")), filialBloqueada = true), lido)
    }

    @Test
    fun `lista com correcao de outro contrato como solucao e recusada`() {
        assertEquals("C13-55295", catalogo.excluidos.single().resolvidoPor)
        assertThrows<IllegalStateException> { CatalogoCorrecoes.carregar("correcao/contrato-22-invalido.json", "SBOGRUPOROVEMA") }
    }
}
