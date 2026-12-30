package br.andrew.sap.services.comercial.correcao

import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.self.vendafutura.EventoContrato
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchRecusadoException
import br.andrew.sap.services.batch.BatchResponse
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.ContratoOcupadoException
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.comercial.operacao.OperacaoIncertaException
import br.andrew.sap.services.comercial.operacao.OperacaoNaoGravadaException
import br.andrew.sap.services.rastreio.EventoContratoDto
import br.andrew.sap.services.rastreio.EventoContratoService
import br.andrew.sap.services.rastreio.HistoricoContratoService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.*

class DecisaoContratoServiceTest {
    private val catalogo = CatalogoCorrecoes("SBOGRUPOROVEMA")
    private val consulta = mock<CorrecaoPendenciaConsulta>()
    private val correcao = mock<CorrecaoPendenciaService>()
    private val eventos = mock<EventoContratoService>()
    private val batch = mock<BatchService>()
    private val trava = mock<TravaContratoVendaFutura>()
    private val service = DecisaoContratoService(catalogo, consulta, correcao, eventos, HistoricoContratoService(eventos), batch, trava)
    private val admin = User("1", "Fulano", UserOriginEnum.EmployeesInfo, "login-1", "", "", listOf(), listOf("admin"))
    private val outro = User("2", "Beltrano", UserOriginEnum.EmployeesInfo, "login-2", "", "", listOf(), listOf("admin"))
    private val motivo = "Devolver a sobra ao cliente"

    /** SAP de mentira: a tabela do historico, com Code unico. */
    private val tabela = mutableMapOf<String, EventoContrato>()
    private val terminadas = mutableSetOf<String>()
    /** Correcoes que o SAP mostra mexidas a mao. */
    private val divergentes = mutableSetOf<String>()

    @BeforeEach
    fun preparar() {
        whenever(batch.run(any<BatchList>())).doAnswer { gravar(it.getArgument(0)) }
        whenever(trava.executar(any(), any<(() -> Unit) -> Any>())).doAnswer { it.getArgument<(() -> Unit) -> Any>(1).invoke {} }
        whenever(consulta.marcas(any())).doAnswer { c -> c.getArgument<List<CorrecaoPendencia>>(0)
            .associate { it.id to MarcaCorrecao(false, emptyList(), it.codigoConclusao in tabela) } }
        whenever(consulta.decisoes(any())).doAnswer { c -> c.getArgument<Collection<Int>>(0).mapNotNull { tabela[DecisaoContratoService.codigo(it)] }
            .associate { it.U_Contrato!! to DecisaoContrato(it.U_Contrato, it.U_Detalhe, it.U_Nome, it.U_Data, it.U_Hora) } }
        whenever(correcao.andamentoSemGravar(any())).doAnswer { c -> c.getArgument<List<CorrecaoPendencia>>(0).associate {
            it.id to when {
                it.id in terminadas || it.codigoConclusao in tabela -> AndamentoCorrecao.CONCLUIDA
                it.id in divergentes -> AndamentoCorrecao.SEM_MARCA
                else -> AndamentoCorrecao.PENDENTE
            } } }
    }

    /** Changeset: um Code repetido desfaz tudo. */
    private fun gravar(lote: BatchList): List<BatchResponse> {
        val linhas = lote.map { it.payload as EventoContrato }
        if (linhas.any { it.Code in tabela }) throw recusa("This entry already exists in the following tables (ODBC -2035)")
        linhas.forEach { tabela[it.Code] = it }
        return emptyList()
    }
    private fun recusa(corpo: String) = BatchRecusadoException("400 - $corpo")
    private fun nadaGravado() = verify(batch, never()).run(any<BatchList>())

    @Test
    fun `registra a decisao com autor e motivo e libera o contrato sem correcoes`() {
        val resposta = service.registrar(717, "  $motivo\n hoje ", admin)
        val evento = tabela.getValue("CORRECAO-DECIDIDA-C717")
        assertEquals(listOf("CORRECAO_DECIDIDA", 717, "Fulano", "$motivo hoje"), listOf(evento.U_Tipo, evento.U_Contrato, evento.U_Nome, evento.U_Detalhe))
        assertTrue(resposta.liberado)
        assertEquals("$motivo hoje", resposta.decisao!!.motivo)
        assertEquals(setOf(717), service.decididos(listOf(717, 369)))
    }

    /** 369 e 474: "nao mexer". Registrar isso como decisao os devolveria as rotinas, o contrario do que foi decidido. */
    @Test
    fun `contrato mantido fora nao aceita decisao nem e liberado por uma que ja exista`() {
        listOf(369, 474).forEach { contrato ->
            assertTrue("fica como está" in assertThrows<IllegalArgumentException> { service.registrar(contrato, motivo, admin) }.message!!)
            tabela[DecisaoContratoService.codigo(contrato)] = EventoContrato(DecisaoContratoService.codigo(contrato), U_Contrato = contrato, U_Tipo = "CORRECAO_DECIDIDA", U_Detalhe = "Não mexer")
        }
        assertEquals(emptySet<Int>(), service.decididos(listOf(369, 474)))
        val lista = service.listar().associateBy { it.contrato }
        listOf(369, 474).forEach { assertEquals(false to true, lista.getValue(it).liberado to lista.getValue(it).mantidoFora) }
        assertEquals(setOf(369, 474), lista.values.filter { it.mantidoFora != null }.map { it.contrato }.toSet())
        nadaGravado()
    }

    @Test
    fun `repetir devolve a primeira decisao e nao grava outra, nem com dois pedidos juntos`() {
        service.registrar(717, motivo, admin)
        val segunda = service.registrar(717, "Transferir para outro contrato", outro)
        assertEquals(listOf("Fulano", motivo), listOf(segunda.decisao!!.nome, segunda.decisao.motivo))
        verify(batch, times(1)).run(any<BatchList>())

        // o outro pedido entrou entre a leitura e a gravacao
        whenever(batch.run(any<BatchList>())).doAnswer {
            val lote = it.getArgument<BatchList>(0)
            tabela["CORRECAO-DECIDIDA-C661"] = (lote.single().payload as EventoContrato).copy(U_Nome = "Beltrano"); gravar(lote) }
        assertEquals("Beltrano", service.registrar(661, motivo, admin).decisao!!.nome)
    }

    @Test
    fun `contrato com correcao na lista so e liberado depois dela`() {
        val ids = catalogo.itens.filter { it.contrato == 177 }.map { it.id }
        val antes = service.registrar(177, motivo, admin)
        assertFalse(antes.liberado)
        assertEquals(ids, antes.correcoesPendentes)
        terminadas += ids
        assertTrue(service.listar().single { it.contrato == 177 }.liberado)
    }

    @Test
    fun `lista mostra todos os excluidos e nenhum sai sem decisao`() {
        terminadas += catalogo.itens.map { it.id }
        val lista = service.listar()
        assertEquals(catalogo.excluidos.map { it.contrato }, lista.map { it.contrato })
        assertEquals(listOf(22), lista.filter { it.liberado }.map { it.contrato }, "a correcao dele e a decisao")
        assertTrue(lista.all { it.decisao == null } && lista.all { it.motivo.isNotBlank() })
        nadaGravado()
    }

    /** A gravacao de cada conclusao e um POST: dentro da requisicao, a lista passava do corte do proxy. */
    @Test
    fun `lista e decisao nao gravam a conclusao das correcoes, e sem ela o contrato nao aparece liberado`() {
        val ids = catalogo.itens.filter { it.contrato == 177 }.map { it.id }
        whenever(correcao.andamentoSemGravar(any())).doAnswer { c -> c.getArgument<List<CorrecaoPendencia>>(0).associate { it.id to AndamentoCorrecao.SEM_REGISTRO } }
        val depois = service.registrar(177, motivo, admin, ids)
        assertEquals(setOf("CORRECAO-DECIDIDA-C177"), tabela.keys, "ja feitas: nao sao aceitas de novo como feitas a mao")
        listOf(depois, service.listar().single { it.contrato == 177 }).forEach {
            assertFalse(it.liberado)
            assertEquals(listOf(emptyList(), emptyList(), ids), listOf(it.correcoesPendentes, it.correcoesDivergentes, it.correcoesSemRegistro))
        }
        verify(correcao, never()).andamento(any())
        verify(eventos, never()).save(any())
    }

    @Test
    fun `sem motivo valido ou fora dos excluidos nada e gravado`() {
        listOf(null, "", "   ", "ok", "x".repeat(255)).forEach { assertThrows<IllegalArgumentException> { service.registrar(717, it, admin) } }
        listOf(1, 131).forEach { assertThrows<IllegalArgumentException> { service.registrar(it, motivo, admin) } }
        assertThrows<IllegalStateException> {
            DecisaoContratoService(CatalogoCorrecoes("OUTRA"), consulta, correcao, eventos, HistoricoContratoService(eventos), batch, trava).registrar(717, motivo, admin) }
        nadaGravado()
    }

    @Test
    fun `recusa do SAP e resposta perdida nao viram liberacao`() {
        whenever(batch.run(any<BatchList>())).doAnswer { throw recusa("invalid table") }
        assertEquals("NADA_GRAVADO", assertThrows<OperacaoNaoGravadaException> { service.registrar(717, motivo, admin) }.codigo)
        whenever(batch.run(any<BatchList>())).doAnswer { throw IllegalStateException("timeout") }
        assertEquals("RESULTADO_INCERTO", assertThrows<OperacaoIncertaException> { service.registrar(717, motivo, admin) }.codigo)
        assertEquals(emptySet<Int>(), service.decididos(listOf(717)))
        // o SAP gravou, so a resposta se perdeu
        whenever(batch.run(any<BatchList>())).doAnswer { gravar(it.getArgument(0)); throw IllegalStateException("timeout") }
        assertTrue(service.registrar(717, motivo, admin).liberado)
    }

    @Test
    fun `documento de pessoa escrito no motivo nao aparece no historico para quem nao e admin`() {
        service.registrar(717, "Devolver ao CPF 123.456.789-09", admin)
        val evento = tabela.values.single()
        assertTrue("123.456.789-09" in EventoContratoDto.de(evento, true).detalhe!!)
        assertFalse("123.456.789-09" in EventoContratoDto.de(evento, false).detalhe!!)
    }

    /** Contrato 174: C3-61846, C2-65175 e C7-71949; nao esta entre os excluidos. */
    @Test
    fun `correcao feita a mao no SAP sai com o motivo e as linhas aceitas ficam no historico`() {
        terminadas += setOf("C3-61846", "C7-71949"); divergentes += "C2-65175"
        val antes = service.listar().single { it.contrato == 174 }
        assertEquals(listOf(listOf("C2-65175"), listOf("C2-65175"), false), listOf(antes.correcoesPendentes, antes.correcoesDivergentes, antes.liberado))
        assertTrue(antes.documentos.any { it.tipo == "NOTA" } && antes.documentos.none { it.tipo == "SAQUE" || it.tipo == "VFEC" })

        val depois = service.registrar(174, motivo, admin, listOf("C2-65175"))
        assertTrue(depois.liberado && depois.correcoesPendentes.isEmpty() && depois.correcoesDivergentes.isEmpty())
        assertEquals(setOf("CORRECAO-DECIDIDA-C174", "CORRECAO-OK-C2-65175-C174"), tabela.keys)
        val linha = tabela.getValue("CORRECAO-OK-C2-65175-C174")
        assertEquals(listOf("CORRECAO_DECIDIDA", "Fulano", "Correção C2-65175 resolvida à mão no SAP: $motivo"), listOf(linha.U_Tipo, linha.U_Nome, linha.U_Detalhe))
        verify(trava).executar(eq(174), any<(() -> Unit) -> Any>())

        service.registrar(174, "Outro motivo qualquer", outro, listOf("C2-65175"))
        verify(batch, times(1)).run(any<BatchList>())
        assertTrue(service.listar().single { it.contrato == 174 }.liberado, "continua na lista, liberado")
    }

    @Test
    fun `so vale o que o admin confirmou e o SAP mostra divergente`() {
        divergentes += setOf("C2-65175", "C7-71949")
        val semConfirmar = assertThrows<IllegalArgumentException> { service.registrar(174, motivo, admin) }
        assertTrue("C2-65175, C7-71949" in semConfirmar.message!!)
        assertTrue("C3-61846" in assertThrows<IllegalArgumentException> { service.registrar(174, motivo, admin, listOf("C2-65175", "C3-61846")) }.message!!, "ainda nao foi feita")
        assertThrows<IllegalArgumentException> { service.registrar(174, motivo, admin, listOf("C1-68037")) }
        assertThrows<IllegalArgumentException> { service.registrar(174, "x".repeat(201), admin, listOf("C2-65175")) }
        nadaGravado()

        val parcial = service.registrar(174, "x".repeat(200), admin, listOf("C2-65175"))
        assertEquals(listOf(listOf("C3-61846", "C7-71949"), listOf("C7-71949"), false), listOf(parcial.correcoesPendentes, parcial.correcoesDivergentes, parcial.liberado))
        assertTrue(tabela.values.all { it.U_Detalhe!!.endsWith("x".repeat(200)) }, "motivo inteiro")
        service.registrar(174, "Conferido depois", outro, listOf("C7-71949"))
        assertEquals("Beltrano", tabela.getValue("CORRECAO-OK-C7-71949-C174").U_Nome)
        assertEquals("Fulano", tabela.getValue("CORRECAO-DECIDIDA-C174").U_Nome)
    }

    @Test
    fun `excluido com correcao feita a mao precisa da decisao e da confirmacao`() {
        val ids = catalogo.itens.filter { it.contrato == 177 }.map { it.id }
        divergentes += ids
        assertFalse(service.registrar(177, motivo, admin).liberado)
        val depois = service.registrar(177, "Conferido no SAP hoje", admin, ids)
        assertTrue(depois.liberado)
        assertEquals(motivo, depois.decisao!!.motivo)
        assertEquals(ids.size + 1, tabela.size)
    }

    @Test
    fun `contrato ocupado, recusa e resposta perdida nao aceitam a correcao`() {
        divergentes += "C2-65175"
        whenever(batch.run(any<BatchList>())).doAnswer { throw recusa("invalid table") }
        assertThrows<OperacaoNaoGravadaException> { service.registrar(174, motivo, admin, listOf("C2-65175")) }
        whenever(batch.run(any<BatchList>())).doAnswer { throw IllegalStateException("timeout") }
        assertThrows<OperacaoIncertaException> { service.registrar(174, motivo, admin, listOf("C2-65175")) }
        whenever(trava.executar(any(), any<(() -> Unit) -> Any>())).doAnswer { throw ContratoOcupadoException("ocupado") }
        assertThrows<ContratoOcupadoException> { service.registrar(174, motivo, admin, listOf("C2-65175")) }
        assertTrue(tabela.isEmpty())
    }

    @Test
    fun `mostra quantos documentos as rotinas estao pulando, e zero depois de liberado`() {
        whenever(consulta.pulados(any())).doReturn(mapOf(29 to 4, 717 to 1))
        val lista = service.listar().associate { it.contrato to it.documentosPulados }
        assertEquals(listOf(4, 1, 0), listOf(29, 717, 369).map(lista::get))
        assertEquals(0, service.registrar(717, motivo, admin).documentosPulados)
    }
}
