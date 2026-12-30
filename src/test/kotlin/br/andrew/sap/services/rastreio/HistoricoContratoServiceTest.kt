package br.andrew.sap.services.rastreio

import br.andrew.sap.model.authentication.IdentidadePortal
import br.andrew.sap.model.sap.sistema.ErrorMsg
import br.andrew.sap.model.sap.sistema.SapError
import br.andrew.sap.model.sap.sistema.SapMessage
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.DocumentoEvento
import br.andrew.sap.model.self.vendafutura.EventoContrato
import br.andrew.sap.model.self.vendafutura.Item
import br.andrew.sap.model.self.vendafutura.TipoEventoContrato
import br.andrew.sap.services.batch.respostaMultipartSap
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.http.HttpStatus
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.client.HttpClientErrorException
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

class HistoricoContratoServiceTest {
    private val eventos = mock<EventoContratoService>()
    private val service = HistoricoContratoService(eventos).also { it.executor = java.util.concurrent.Executor { r -> r.run() } }

    @BeforeEach
    fun antes() {
        CarimboPortal.clock = Clock.fixed(Instant.parse("2026-12-17T02:10:05Z"), ZoneId.of("UTC"))
        CarimboPortal.zona = ZoneId.of("America/Porto_Velho")
    }

    @AfterEach
    fun depois() {
        CarimboPortal.clock = Clock.systemUTC()
        CarimboPortal.resolver = IdentidadePortal::doLogin
        SecurityContextHolder.clearContext()
    }

    private fun gravado(): EventoContrato {
        val captor = argumentCaptor<EventoContrato>()
        verify(eventos).save(captor.capture())
        return captor.firstValue
    }

    @Test
    fun `linha leva usuario logado, data e hora do negocio, documento, valores e detalhe`() {
        SecurityContextHolder.getContext().authentication =
            User("45", "Fulano", UserOriginEnum.SalePerson, "12345678900", "f@empresa.com.br", bussinesPlace = listOf(2))
                .also { it.employeeId = 123; it.salesPersonCode = 45 }
        service.registrar(700, TipoEventoContrato.TROCA, DocumentoEvento("ODPI", 55, 1055), BigDecimal("10.50"),
            "x".repeat(300), BigDecimal("1.00"), BigDecimal("2.00"))
        val linha = gravado()
        assertEquals("TROCA-ODPI-55-C700", linha.Code)
        assertEquals("TROCA", linha.Name)
        assertEquals(700, linha.U_Contrato)
        assertEquals("TROCA", linha.U_Tipo)
        assertEquals("Fulano", linha.U_Nome)
        assertEquals("12345678900", linha.U_Usuario)
        assertEquals(123, linha.U_EmpId)
        assertEquals(45, linha.U_SlpCode)
        assertEquals("f@empresa.com.br", linha.U_Email)
        // 02:10 UTC do dia 17 ainda e dia 16 em Porto Velho
        assertEquals("2026-12-16", linha.U_Data)
        assertEquals("22:10:05", linha.U_Hora)
        assertEquals("ODPI", linha.U_DocTipo)
        assertEquals(55, linha.U_DocEntry)
        assertEquals(1055, linha.U_DocNum)
        assertEquals(10.5, linha.U_Valor)
        assertEquals(1.0, linha.U_FreteAntes)
        assertEquals(2.0, linha.U_FreteDepois)
        assertEquals(254, linha.U_Detalhe!!.length)
    }

    @Test
    fun `sem usuario logado e sem autor vira Sistema`() {
        service.registrar(700, TipoEventoContrato.STATUS_ALTERADO, detalhe = "De aberto para entregue")
        val linha = gravado()
        assertEquals("Sistema", linha.U_Nome)
        assertEquals("sistema", linha.U_Usuario)
        assertNull(linha.U_DocTipo)
        assertEquals(32, linha.Code.length, "evento sem documento tem Code unico")
    }

    @Test
    fun `autor informado vence o logado e contrato invalido nao grava`() {
        service.registrar(700, TipoEventoContrato.CRIADO, autor = IdentidadePortal("Beltrano", "beltrano"))
        assertEquals("beltrano", gravado().U_Usuario)
        service.registrar(null, TipoEventoContrato.CRIADO)
        service.registrar(0, TipoEventoContrato.CRIADO)
        verify(eventos, times(1)).save(any())
    }

    @Test
    fun `Code fixo por documento ou chave e contrato, unico sem eles, sempre ate 50`() {
        assertEquals("NOTA_EMITIDA-OINV-9-C7", HistoricoContratoService.codigo(TipoEventoContrato.NOTA_EMITIDA, DocumentoEvento("OINV", 9), null, 7))
        assertEquals("LIB-x-C7", HistoricoContratoService.codigo(TipoEventoContrato.LIBERACAO_USADA, DocumentoEvento("OINV", 9), "LIB-x", 7))
        // o mesmo adiantamento vinculado depois a outro contrato e outra linha
        assertNotEquals(HistoricoContratoService.codigo(TipoEventoContrato.ADIANTAMENTO_VINCULADO, DocumentoEvento("ODPI", 5), null, 1),
            HistoricoContratoService.codigo(TipoEventoContrato.ADIANTAMENTO_VINCULADO, DocumentoEvento("ODPI", 5), null, 2))
        assertNotEquals(HistoricoContratoService.codigo(TipoEventoContrato.TROCA, null, null, 7),
            HistoricoContratoService.codigo(TipoEventoContrato.TROCA, null, null, 7))
        // chave longa usa hash, o contrato nao e cortado
        val longo = HistoricoContratoService.codigo(TipoEventoContrato.TROCA, null, "x".repeat(80), Int.MAX_VALUE)
        assertEquals(50, longo.length)
        assertTrue(longo.endsWith("-C${Int.MAX_VALUE}"), longo)
        TipoEventoContrato.entries.forEach {
            val codigo = HistoricoContratoService.codigo(it, DocumentoEvento("ODPI", Int.MAX_VALUE), null, Int.MAX_VALUE)
            assertTrue(codigo.length <= 50 && codigo.endsWith("-C${Int.MAX_VALUE}"), codigo)
        }
    }

    @ParameterizedTest
    @EnumSource(TipoEventoContrato::class)
    fun `cada tipo de evento vira uma linha com o seu tipo`(tipo: TipoEventoContrato) {
        service.registrar(700, tipo, DocumentoEvento("OINV", 1, 2))
        assertEquals(tipo.name, gravado().U_Tipo)
        assertEquals(tipo, TipoEventoContrato.de(tipo.name))
    }

    @Test
    fun `falha do SAP so vira log, inclusive o Code repetido da nova tentativa`() {
        whenever(eventos.save(any())).thenThrow(HttpClientErrorException.create(HttpStatus.BAD_REQUEST, "Bad Request",
            org.springframework.http.HttpHeaders(), """{"error":{"code":-2035,"message":"This entry already exists"}}""".toByteArray(), null))
        service.registrar(700, TipoEventoContrato.NOTA_EMITIDA, DocumentoEvento("OINV", 1))
        whenever(eventos.save(any())).thenThrow(RuntimeException("SAP fora"))
        service.registrar(700, TipoEventoContrato.NOTA_EMITIDA, DocumentoEvento("OINV", 1))
        assertTrue(HistoricoContratoService.repetido("""{"error":{"code":-2035}}"""))
        assertFalse(HistoricoContratoService.repetido("timeout"))
    }

    @Test
    fun `aviso de recusa registra so o codigo numerico do SAP`() {
        val logger = LoggerFactory.getLogger(HistoricoContratoService::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().also { it.start(); logger.addAppender(it) }
        val dados = "DADO_CLIENTE_DE_TESTE"
        fun resposta(codigo: String) = HttpClientErrorException.create(HttpStatus.BAD_REQUEST, "Bad Request",
            org.springframework.http.HttpHeaders(), """{"error":{"code":$codigo,"message":"$dados"}}""".toByteArray(), null)
        val direto = resposta("-5002")
        val convertido = SapError(ErrorMsg("-2028", SapMessage("pt-br", dados))).getError(resposta("-2028"), dados)
        whenever(eventos.save(any())).thenThrow(direto).thenAnswer { throw convertido }.thenThrow(resposta('"' + dados + '"'))

        try {
            for (documento in 1..3) service.registrar(700, TipoEventoContrato.NOTA_EMITIDA, DocumentoEvento("OINV", documento))
            val avisos = appender.list.filter { it.level == Level.WARN }
            assertEquals(3, avisos.size)
            assertTrue(avisos[0].formattedMessage.contains("HTTP 400, código SAP -5002"))
            assertTrue(avisos[1].formattedMessage.contains("HTTP 400, código SAP -2028"))
            assertTrue(avisos[2].formattedMessage.contains("HTTP 400, código SAP indisponível"))
            assertTrue(avisos.none { it.formattedMessage.contains(dados) || it.throwableProxy != null })
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    @Test
    fun `fila cheia ou identidade com erro nao propagam`() {
        service.executor = java.util.concurrent.Executor { throw java.util.concurrent.RejectedExecutionException("cheia") }
        service.registrar(700, TipoEventoContrato.CANCELADO)
        CarimboPortal.resolver = { throw IllegalStateException("x") }
        SecurityContextHolder.getContext().authentication = User("1", "a", UserOriginEnum.EmployeesInfo, "a", bussinesPlace = listOf())
        service.executor = java.util.concurrent.Executor { r -> r.run() }
        service.registrar(700, TipoEventoContrato.CANCELADO)
        assertEquals("sistema", gravado().U_Usuario)
    }

    @Test
    fun `registra cada nota de contrato do carregamento confirmada no changeset`() {
        val nota = 201 to """{"DocObjectCode":"oInvoices","DocEntry":10,"DocNum":110,"DocTotal":250.75,"U_venda_futura":700}"""
        service.registrarNotasEmitidas(respostaMultipartSap(
            nota, nota,
            201 to """{"DocObjectCode":"oInvoices","DocEntry":13,"DocNum":113,"DocTotal":70,"U_venda_futura":701}""",
            201 to """{"DocObjectCode":"oInvoices","DocEntry":11,"DocNum":111,"U_venda_futura":0}""",
            200 to """{"DocObjectCode":"oInvoices","DocEntry":14,"DocNum":114,"U_venda_futura":700}""",
            201 to """{"DocObjectCode":"oInvoices","DocNum":112,"U_venda_futura":700}""",
            201 to """{"DocObjectCode":"oDeliveryNotes","DocEntry":12,"U_venda_futura":700}""",
            204 to null,
            201 to "{inválido",
        ), "Ordem de carregamento 5")

        val captor = argumentCaptor<EventoContrato>()
        verify(eventos, times(2)).save(captor.capture())
        val linhas = captor.allValues
        assertEquals(listOf("NOTA_EMITIDA-OINV-10-C700", "NOTA_EMITIDA-OINV-13-C701"), linhas.map { it.Code })
        assertEquals(listOf(110, 113), linhas.map { it.U_DocNum })
        assertEquals(listOf(250.75, 70.0), linhas.map { it.U_Valor })
        assertTrue(linhas.all { it.U_Detalhe == "Ordem de carregamento 5" })
    }

    @Test
    fun `falha ao gravar o historico de uma nota nao interrompe o registro das demais`() {
        whenever(eventos.save(any())).thenThrow(IllegalStateException("Indisponível"))
            .thenReturn(br.andrew.sap.infrastructure.odata.OData())

        service.registrarNotasEmitidas(respostaMultipartSap(
            201 to """{"DocObjectCode":"oInvoices","DocEntry":10,"U_venda_futura":700}""",
            201 to """{"DocObjectCode":"oInvoices","DocEntry":11,"U_venda_futura":700}""",
        ), "Ordem de carregamento 5")

        val captor = argumentCaptor<EventoContrato>()
        verify(eventos, times(2)).save(captor.capture())
        assertEquals(listOf(10, 11), captor.allValues.map { it.U_DocEntry })
    }

    @Test
    fun `changeset de erro nao registra nota mesmo se tiver campos de documento`() {
        service.registrarNotasEmitidas(respostaMultipartSap(
            400 to """{"DocObjectCode":"oInvoices","DocEntry":10,"U_venda_futura":700,"error":{"code":"-10","message":"Recusado"}}"""
        ), "Ordem de carregamento 5")

        verify(eventos, never()).save(any())
    }

    @Test
    fun `lista em ordem de data e hora`() {
        val filtro = argumentCaptor<br.andrew.sap.infrastructure.odata.Filter>()
        whenever(eventos.getAll(org.mockito.kotlin.eq(EventoContrato::class.java), filtro.capture()))
            .thenReturn(listOf(
                EventoContrato("b", U_Data = "2026-12-17", U_Hora = "10:00:00"),
                EventoContrato("a", U_Data = "2026-12-16", U_Hora = "23:00:00"),
                EventoContrato("c", U_Data = "2026-12-17", U_Hora = "09:00:00")))
        assertEquals(listOf("a", "c", "b"), service.listar(700).map { it.Code })
        assertTrue(filtro.firstValue.toString().contains("U_Contrato eq 700"), filtro.firstValue.toString())
    }
}

class HistoricoTrocaDetalheTest {
    @Test
    fun `detalhe da troca lista o que sai e o que entra`() {
        val pedido = br.andrew.sap.model.self.vendafutura.PedidoTroca("658",
            listOf(br.andrew.sap.model.self.vendafutura.ItemTroca("A", 10.0, 52.91)),
            listOf(br.andrew.sap.model.sap.documents.base.Product("B", "1e1", "53.0"),
                br.andrew.sap.model.sap.documents.base.Product("C", "2,5", "53.0")))
        org.junit.jupiter.api.Assertions.assertEquals("Sai: A 10; entra: B 10, C 2.5", HistoricoContratoService.detalheTroca(pedido))
        org.junit.jupiter.api.Assertions.assertEquals("entra: B 10",
            HistoricoContratoService.detalheTroca(br.andrew.sap.model.self.vendafutura.PedidoTroca("658", listOf(),
                listOf(br.andrew.sap.model.sap.documents.base.Product("B", "10.0", "53.0")))))
    }
}

class HistoricoTrocaChaveTest {
    private fun chave(contrato: Int = 658, assinatura: String = "abc", devolvidos: List<Int> = listOf(2),
                      gerados: List<String> = listOf("oDownPayments:900"), liberacoes: List<String> = listOf(),
                      valores: List<BigDecimal> = listOf(BigDecimal("10.00"))) =
        HistoricoContratoService.chaveTroca(contrato, assinatura, devolvidos, gerados, liberacoes, valores)

    @Test
    fun `chave da troca e a mesma na nova tentativa e muda entre trocas de verdade`() {
        org.junit.jupiter.api.Assertions.assertEquals(chave(), chave(gerados = listOf("oDownPayments:900")))
        org.junit.jupiter.api.Assertions.assertEquals(chave(gerados = listOf("a:1", "b:2")), chave(gerados = listOf("b:2", "a:1")))
        listOf(chave(contrato = 659), chave(assinatura = "abd"), chave(devolvidos = listOf(3)),
            chave(gerados = listOf("oDownPayments:901")), chave(liberacoes = listOf("n1")),
            chave(valores = listOf(BigDecimal("10.01")))).forEach {
            org.junit.jupiter.api.Assertions.assertNotEquals(chave(), it)
        }
        org.junit.jupiter.api.Assertions.assertEquals(chave(), chave(valores = listOf(BigDecimal("10.000"))))
        val code = HistoricoContratoService.codigo(TipoEventoContrato.TROCA, null, chave(), Int.MAX_VALUE)
        org.junit.jupiter.api.Assertions.assertTrue(code.length <= 50 && code.startsWith("TROCA-") && code.endsWith("-C${Int.MAX_VALUE}"), code)
    }
}

class AcessoLeituraContratoTest {
    private val contrato = Contrato(1, "C1", mutableListOf(Item("A", "", 1.0, 1.0, 1.0, 0.0, 0.0, "SC")), 45, "X", 2)

    private fun usuario(roles: List<String>, filiais: List<Int> = listOf(2), slp: Int? = null, id: String = "9",
                        origem: UserOriginEnum = UserOriginEnum.EmployeesInfo) =
        User(id, "Fulano", origem, "u", bussinesPlace = filiais, roles = roles).also { it.salesPersonCode = slp }

    @Test
    fun `admin ve qualquer contrato`() {
        assertTrue(br.andrew.sap.services.security.acesso.AcessoLeituraDocumentoVenda.pode(usuario(listOf("admin"), filiais = listOf()), contrato.U_vendedor, contrato.U_filial))
    }

    @Test
    fun `na filial do contrato vendedor_admin, papel vf ou o vendedor do contrato`() {
        assertTrue(br.andrew.sap.services.security.acesso.AcessoLeituraDocumentoVenda.pode(usuario(listOf("vendedor_admin")), contrato.U_vendedor, contrato.U_filial))
        assertTrue(br.andrew.sap.services.security.acesso.AcessoLeituraDocumentoVenda.pode(usuario(listOf("vf_adiantamento")), contrato.U_vendedor, contrato.U_filial))
        assertTrue(br.andrew.sap.services.security.acesso.AcessoLeituraDocumentoVenda.pode(usuario(listOf("vendedor"), slp = 45), contrato.U_vendedor, contrato.U_filial))
        assertTrue(br.andrew.sap.services.security.acesso.AcessoLeituraDocumentoVenda.pode(usuario(listOf("vendedor"), id = "45", origem = UserOriginEnum.SalePerson), contrato.U_vendedor, contrato.U_filial))
    }

    @Test
    fun `outro vendedor, colaborador com mesmo numero ou outra filial nao ve`() {
        assertFalse(br.andrew.sap.services.security.acesso.AcessoLeituraDocumentoVenda.pode(usuario(listOf("vendedor"), slp = 46), contrato.U_vendedor, contrato.U_filial))
        assertFalse(br.andrew.sap.services.security.acesso.AcessoLeituraDocumentoVenda.pode(usuario(listOf("vendedor"), id = "45"), contrato.U_vendedor, contrato.U_filial))
        assertFalse(br.andrew.sap.services.security.acesso.AcessoLeituraDocumentoVenda.pode(usuario(listOf("vendedor_admin"), filiais = listOf(3)), contrato.U_vendedor, contrato.U_filial))
        // o dono ve em qualquer filial (decisao de 2026-12-28)
        assertTrue(br.andrew.sap.services.security.acesso.AcessoLeituraDocumentoVenda.pode(usuario(listOf("vendedor"), filiais = listOf(3), slp = 45), contrato.U_vendedor, contrato.U_filial))
    }

    @Test
    fun `usuario do portal so vai para admin`() {
        val evento = EventoContrato("x", U_Tipo = "NOTA_EMITIDA", U_Usuario = "12345678900", U_Nome = "Fulano",
            U_Data = "2026-12-17T00:00:00Z", U_DocEntry = 0)
        assertEquals("12345678900", EventoContratoDto.de(evento, admin = true).usuario)
        val dto = EventoContratoDto.de(evento, admin = false)
        assertNull(dto.usuario)
        assertEquals("Fulano", dto.nome)
        assertEquals("2026-12-17", dto.data)
        assertEquals("Nota de entrega emitida", dto.descricao)
        assertNull(dto.docEntry)
    }

    @Test
    fun `nome que e o login ou parece CPF vira nome neutro para quem nao e admin`() {
        listOf("12345678900", "123.456.789-00", "", null).forEach { nome ->
            val evento = EventoContrato("x", U_Tipo = "CRIADO", U_Usuario = "12345678900", U_Nome = nome, U_EmpId = 5, U_SlpCode = 7)
            assertEquals("Usuário do portal (E5/V7)", EventoContratoDto.de(evento, admin = false).nome, nome)
            assertEquals(nome, EventoContratoDto.de(evento, admin = true).nome)
        }
        val semCodigo = EventoContrato("x", U_Tipo = "CRIADO", U_Usuario = "fulano", U_Nome = "fulano")
        assertEquals("Usuário do portal", EventoContratoDto.de(semCodigo, admin = false).nome)
        assertEquals("Sistema", EventoContratoDto.de(EventoContrato("x", U_Tipo = "STATUS_ALTERADO", U_Usuario = "sistema",
            U_Nome = "Sistema"), admin = false).nome)
    }
    @Test
    fun `detalhe legado de liberacao nao e exposto a nao administrador`() {
        val evento = EventoContrato(Code = "x", Name = "LIBERACAO_USADA", U_Contrato = 7,
            U_Tipo = "LIBERACAO_USADA", U_Nome = "Nome", U_Usuario = "outro", U_Detalhe =
                "solicitada por 12345678900; liberada por login.aprovador")
        listOf("LIBERACAO_USADA", "DESCONTO_LIBERADO", "LIBERACAO_CANCELADA").forEach { tipo ->
            assertNull(EventoContratoDto.de(evento.copy(U_Tipo = tipo), false).detalhe)
        }
        assertTrue(EventoContratoDto.de(evento, true).detalhe!!.contains("12345678900"))
    }

    @Test
    fun `detalhe de liberacao com nomes verificados e visivel para admin e nao admin`() {
        val texto = HistoricoContratoService.DETALHE_LIBERACAO_NOMES_SEGUROS +
            "Regra FRETE_TROCA; solicitada por Vendedora Real; liberada por Aprovador Real"
        val evento = EventoContrato(Code = "x", Name = "LIBERACAO_USADA", U_Contrato = 7,
            U_Tipo = "LIBERACAO_USADA", U_Nome = "Vendedora Real", U_Usuario = "12345678900", U_Detalhe = texto)
        val admin = EventoContratoDto.de(evento, admin = true)
        val naoAdmin = EventoContratoDto.de(evento, admin = false)
        assertTrue(admin.detalhe!!.contains("Regra FRETE_TROCA") && admin.detalhe.contains("Vendedora Real") &&
            admin.detalhe.contains("Aprovador Real"))
        assertEquals("Regra FRETE_TROCA; solicitada por Vendedora Real; liberada por Aprovador Real", naoAdmin.detalhe)
        assertNull(naoAdmin.usuario)
        assertFalse(naoAdmin.detalhe!!.contains("12345678900"))
    }

    @Test
    fun `codes longos diferem nos ultimos digitos do documento`() {
        val tipo = TipoEventoContrato.ADIANTAMENTO_SUBSTITUIDO
        fun codigo(id: Int) = HistoricoContratoService.codigo(tipo, DocumentoEvento("ODPI", id), null, Int.MAX_VALUE)
        val primeiro = codigo(Int.MAX_VALUE - 1)
        val segundo = codigo(Int.MAX_VALUE)
        assertNotEquals(primeiro, segundo)
        assertEquals(primeiro, codigo(Int.MAX_VALUE - 1))
        assertTrue(listOf(primeiro, segundo).all { it.length <= 50 && it.endsWith("-C${Int.MAX_VALUE}") })
    }


    @Test
    fun `nome que contem o CPF do login nao vai para quem nao e admin`() {
        val evento = EventoContrato(Code = "x", Name = "CRIADO", U_Contrato = 7, U_Tipo = "CRIADO",
            U_Nome = "Maria 123.456.789-00", U_Usuario = "12345678900", U_SlpCode = 45)
        assertEquals("Usuário do portal (V45)", EventoContratoDto.de(evento, admin = false).nome)
        assertEquals("Maria 123.456.789-00", EventoContratoDto.de(evento, admin = true).nome)
    }

    @Test
    fun `detalhe de liberacao sem a marca atual fica so com admin e o atual mascara CPF e login que tenham passado`() {
        val semMarca = EventoContrato(Code = "x", Name = "LIBERACAO_USADA", U_Contrato = 7, U_Tipo = "LIBERACAO_USADA",
            U_Nome = "Maria", U_Usuario = "12345678900", U_Detalhe = "Regra FRETE_TROCA; solicitada por Maria 12345678900; liberada por Joao")
        assertNull(EventoContratoDto.de(semMarca, admin = false).detalhe)
        assertEquals("Regra FRETE_TROCA; solicitada por Maria 12345678900; liberada por Joao", EventoContratoDto.de(semMarca, admin = true).detalhe)

        val atual = semMarca.copy(U_Detalhe = HistoricoContratoService.DETALHE_LIBERACAO_NOMES_SEGUROS +
            "Regra FRETE_TROCA; solicitada por Maria 123.456.789-00; liberada por Joao 98765432100")
        val naoAdmin = EventoContratoDto.de(atual, admin = false).detalhe!!
        assertEquals("Regra FRETE_TROCA; solicitada por Maria ***; liberada por Joao ***", naoAdmin)
        val comLogin = semMarca.copy(U_Usuario = "maria.login", U_Detalhe = HistoricoContratoService.DETALHE_LIBERACAO_NOMES_SEGUROS +
            "Regra FRETE_TROCA; solicitada por Maria MARIA.LOGIN; liberada por Joao")
        assertFalse(EventoContratoDto.de(comLogin, admin = false).detalhe!!.contains("maria.login", ignoreCase = true))
    }
}
