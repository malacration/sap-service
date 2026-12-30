package br.andrew.sap.services.security.liberacao

import org.mockito.kotlin.whenever
import br.andrew.sap.services.cadastro.EmployeesInfoService
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.model.authentication.User
import br.andrew.sap.services.integracao.TelegramRequestService
import br.andrew.sap.services.security.TravaOtpService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class LiberacaoContratoServiceTest {

    private val otp = TravaOtpService("segredo-de-teste", 120, 6)
    private val store = InMemoryLiberacaoStore()
    private val telegram = mock<TelegramRequestService>()
    private val agora = Instant.parse("2026-12-16T12:00:30Z")
    private val service = LiberacaoContratoService(store, otp, telegram, 30, 5, 5, 10, 60).also {
        it.clock = Clock.fixed(agora, ZoneOffset.UTC)
    }
    private val janela = otp.janelaAtual(agora.epochSecond)
    private val liberador = Solicitante("L1", "Liberador", login = "login.liberador")
    private val vendedor = Solicitante("V1", "Vendedor", login = "login.vendedor")

    private fun codigo(regra: RegraLiberacaoContrato, contrato: Int, j: Long = janela,
                       limite: Double? = if (regra == RegraLiberacaoContrato.DESCONTO_CONTRATO) 10.0 else null,
                       vencimento: LocalDate? = null,
                       frete: java.math.BigDecimal? = if (regra == RegraLiberacaoContrato.FRETE_TROCA) java.math.BigDecimal("7.20") else null): String {
        service.registrarEmissao(regra, contrato, j, liberador, limite, vencimento, frete)
        return otp.gerar(regra.name, j, contrato.toString())
    }

    private fun nonce(regra: RegraLiberacaoContrato = RegraLiberacaoContrato.FRETE_TROCA, contrato: Int = 658,
                      quem: Solicitante = vendedor) =
        service.trocarCodigo(contrato, regra.name, codigo(regra, contrato), quem).nonce

    @Test
    fun `codigo valido vira nonce amarrado a contrato usuario e regra`() {
        val emitida = service.trocarCodigo(658, "frete_troca", codigo(RegraLiberacaoContrato.FRETE_TROCA, 658), vendedor)

        assertEquals("FRETE_TROCA", emitida.regra)
        assertEquals(658, emitida.contrato)
        assertEquals(agora.plusSeconds(1800).toString(), emitida.expiraEm)
        assertTrue(emitida.nonce.length >= 43, "256 bits em base64url")
        // so o hash do nonce e guardado
        assertFalse(store.nonces.containsKey(emitida.nonce))
        val guardada = store.nonces.values.single()
        assertEquals("V1", guardada.usuario)
        assertEquals("L1", guardada.geradoPorId)
    }

    @Test
    fun `codigo da janela anterior ainda vale, o de duas janelas atras nao`() {
        val anterior = codigo(RegraLiberacaoContrato.FRETE_TROCA, 1, janela - 1)
        service.trocarCodigo(1, "FRETE_TROCA", anterior, vendedor)

        val velho = codigo(RegraLiberacaoContrato.FRETE_TROCA, 2, janela - 2)
        assertThrows<IllegalArgumentException> { service.trocarCodigo(2, "FRETE_TROCA", velho, vendedor) }
    }

    @Test
    fun `codigo de outro contrato nao vale`() {
        val doOutro = codigo(RegraLiberacaoContrato.FRETE_TROCA, 517)
        assertThrows<IllegalArgumentException> { service.trocarCodigo(658, "FRETE_TROCA", doOutro, vendedor) }
    }

    @Test
    fun `codigo de outra regra nao vale`() {
        val desconto = codigo(RegraLiberacaoContrato.DESCONTO_CONTRATO, 658)
        assertThrows<IllegalArgumentException> { service.trocarCodigo(658, "FRETE_TROCA", desconto, vendedor) }
    }

    @Test
    fun `codigo sem registro de quem gerou e recusado`() {
        val semRegistro = otp.gerar("FRETE_TROCA", janela, "658")
        val erro = assertThrows<IllegalArgumentException> { service.trocarCodigo(658, "FRETE_TROCA", semRegistro, vendedor) }
        assertTrue(erro.message!!.contains("não reconhecido"))
    }

    @Test
    fun `o mesmo codigo nao gera dois nonces`() {
        val c = codigo(RegraLiberacaoContrato.FRETE_TROCA, 658)
        service.trocarCodigo(658, "FRETE_TROCA", c, vendedor)
        assertThrows<IllegalStateException> { service.trocarCodigo(658, "FRETE_TROCA", c, Solicitante("V2", "Outro")) }
    }

    @Test
    fun `regra que nao e de contrato e recusada`() {
        assertThrows<IllegalArgumentException> { service.trocarCodigo(658, "CUSTO", "ABCDEF", vendedor) }
    }

    @Test
    fun `tentativas erradas bloqueiam o contrato`() {
        repeat(5) {
            assertThrows<IllegalArgumentException> { service.trocarCodigo(658, "FRETE_TROCA", "000000", vendedor) }
        }
        val certo = codigo(RegraLiberacaoContrato.FRETE_TROCA, 658)
        val erro = assertThrows<IllegalStateException> { service.trocarCodigo(658, "FRETE_TROCA", certo, vendedor) }
        assertTrue(erro.message!!.contains("Muitas tentativas"))
    }

    @Test
    fun `tentativa conta antes de validar, por usuario, e o codigo certo zera o contador`() {
        repeat(4) { assertThrows<IllegalArgumentException> { service.trocarCodigo(658, "FRETE_TROCA", "000000", vendedor) } }
        assertEquals(4L, store.falhas(658, "FRETE_TROCA", "V1"))

        // outro vendedor nao herda o bloqueio do primeiro
        val outro = Solicitante("V2", "Outro")
        service.trocarCodigo(658, "FRETE_TROCA", codigo(RegraLiberacaoContrato.FRETE_TROCA, 658), outro)
        assertEquals(0L, store.falhas(658, "FRETE_TROCA", "V2"))
        assertEquals(5L, store.falhas(658, "FRETE_TROCA", null), "o contador do contrato soma todos")
    }

    @Test
    fun `teto por contrato barra a soma de varios usuarios`() {
        repeat(20) { i ->
            assertThrows<IllegalArgumentException> { service.trocarCodigo(658, "FRETE_TROCA", "000000", Solicitante("U$i", "U")) }
        }
        val erro = assertThrows<IllegalStateException> {
            service.trocarCodigo(658, "FRETE_TROCA", codigo(RegraLiberacaoContrato.FRETE_TROCA, 658), vendedor)
        }
        assertTrue(erro.message!!.contains("Muitas tentativas"))
    }

    @Test
    fun `um usuario martelando depois de bloqueado nao tranca o contrato para os outros`() {
        repeat(40) { runCatching { service.trocarCodigo(658, "FRETE_TROCA", "000000", vendedor) } }
        assertEquals(5L, store.falhas(658, "FRETE_TROCA", null), "so as tentativas dentro do teto do usuario contam no contrato")
        val outro = Solicitante("V2", "Outro")
        service.trocarCodigo(658, "FRETE_TROCA", codigo(RegraLiberacaoContrato.FRETE_TROCA, 658), outro)
    }

    @Test
    fun `gravacao sem resposta do SAP nao devolve o nonce`() {
        val n = nonce()
        assertThrows<org.springframework.web.client.ResourceAccessException> {
            service.executar(658, vendedor, listOf(n), setOf(RegraLiberacaoContrato.FRETE_TROCA)) {
                throw org.springframework.web.client.ResourceAccessException("Read timed out")
            }
        }
        assertEquals(1, store.reservas.size, "fica reservado ate expirar com o nonce")
        assertThrows<IllegalStateException> {
            service.executar(658, vendedor, listOf(n), setOf(RegraLiberacaoContrato.FRETE_TROCA)) { "segunda" }
        }
    }

    @Test
    fun `um nonce ativo por contrato usuario e regra - o novo substitui o anterior`() {
        val primeiro = service.trocarCodigo(658, "FRETE_TROCA", codigo(RegraLiberacaoContrato.FRETE_TROCA, 658, janela - 1), vendedor).nonce
        val segundo = nonce()

        assertNotEquals(primeiro, segundo)
        assertEquals(1, store.nonces.size)
        assertTrue(service.disponiveis(658, "V1", listOf(primeiro)).isEmpty())
        assertEquals(setOf(RegraLiberacaoContrato.FRETE_TROCA), service.disponiveis(658, "V1", listOf(segundo)).keys)
    }

    @Test
    fun `liberacao usada vai para o historico com regra, quem pediu e quem liberou, e desconto tem tipo proprio`() {
        val historico = br.andrew.sap.services.rastreio.HistoricoDeTeste()
        service.historico = historico.service
        val frete = nonce()
        val desconto = nonce(RegraLiberacaoContrato.DESCONTO_CONTRATO)
        service.executar(658, vendedor, listOf(frete, desconto),
            setOf(RegraLiberacaoContrato.FRETE_TROCA, RegraLiberacaoContrato.DESCONTO_CONTRATO),
            detalhes = { mapOf(RegraLiberacaoContrato.FRETE_TROCA to "frete 7,20") }) { "ok" }
        val linhas = historico.linhas().associateBy { it.U_Tipo }
        assertEquals(setOf("LIBERACAO_USADA", "DESCONTO_LIBERADO"), linhas.keys)
        val usada = linhas.getValue("LIBERACAO_USADA")
        assertEquals(658, usada.U_Contrato)
        assertTrue(usada.U_Detalhe!!.contains("FRETE_TROCA") &&
            usada.U_Detalhe!!.contains("solicitada por Vendedor") && usada.U_Detalhe!!.contains("liberada por Liberador") &&
            usada.U_Detalhe!!.contains("frete 7,20"), usada.U_Detalhe)
        assertTrue(usada.U_Detalhe!!.startsWith(br.andrew.sap.services.rastreio.HistoricoContratoService.DETALHE_LIBERACAO_NOMES_SEGUROS))
        assertTrue(linhas.getValue("DESCONTO_LIBERADO").U_Detalhe!!.contains("teto 10.0%"))
        // nada derivado do nonce vai para o SAP
        historico.linhas().forEach { linha -> listOf(frete, desconto).forEach { assertFalse(linha.Code.contains(it.take(10))) } }
    }

    @Test
    fun `gravacao que falha nao registra liberacao usada, cancelar registra`() {
        val historico = br.andrew.sap.services.rastreio.HistoricoDeTeste()
        service.historico = historico.service
        val n = nonce()
        assertThrows<RuntimeException> {
            service.executar(658, vendedor, listOf(n), setOf(RegraLiberacaoContrato.FRETE_TROCA)) { throw RuntimeException("SAP fora") }
        }
        assertTrue(historico.linhas().isEmpty())
        service.cancelar(658, "FRETE_TROCA", vendedor)
        assertEquals(listOf("LIBERACAO_CANCELADA"), historico.tipos())
    }

    @Test
    fun `reservar sem nonce lista o que falta`() {
        val erro = assertThrows<LiberacaoNecessariaException> {
            service.reservar(658, "V1", null, setOf(RegraLiberacaoContrato.FRETE_TROCA, RegraLiberacaoContrato.DESCONTO_CONTRATO))
        }
        assertEquals(setOf(RegraLiberacaoContrato.FRETE_TROCA, RegraLiberacaoContrato.DESCONTO_CONTRATO), erro.regras)
    }

    @Test
    fun `nonce de outro usuario ou contrato nao serve`() {
        val n = nonce()
        assertThrows<LiberacaoNecessariaException> { service.reservar(658, "OUTRO", listOf(n), setOf(RegraLiberacaoContrato.FRETE_TROCA)) }
        assertThrows<LiberacaoNecessariaException> { service.reservar(517, "V1", listOf(n), setOf(RegraLiberacaoContrato.FRETE_TROCA)) }
        assertThrows<LiberacaoNecessariaException> { service.reservar(658, "V1", listOf(n), setOf(RegraLiberacaoContrato.DESCONTO_CONTRATO)) }
    }

    @Test
    fun `nonce expirado nao serve`() {
        val n = nonce()
        service.clock = Clock.fixed(agora.plusSeconds(1801), ZoneOffset.UTC)
        assertThrows<LiberacaoNecessariaException> { service.reservar(658, "V1", listOf(n), setOf(RegraLiberacaoContrato.FRETE_TROCA)) }
    }

    @Test
    fun `previa confere sem consumir`() {
        val n = nonce()
        repeat(2) {
            assertEquals(setOf(RegraLiberacaoContrato.FRETE_TROCA), service.disponiveis(658, "V1", listOf(n)).keys)
        }
        assertEquals(1, store.nonces.size)
        assertTrue(store.reservas.isEmpty())
    }

    @Test
    fun `gravacao com sucesso consome o nonce - uso unico`() {
        val n = nonce()
        val resultado = service.executar(658, vendedor, listOf(n), setOf(RegraLiberacaoContrato.FRETE_TROCA),
            detalhes = { mapOf(RegraLiberacaoContrato.FRETE_TROCA to "frete 7,20/sc") }) { "gravado" }

        assertEquals("gravado", resultado)
        assertTrue(store.nonces.isEmpty())
        assertTrue(store.reservas.isEmpty())
        assertTrue(store.ativas.isEmpty())
        assertThrows<LiberacaoNecessariaException> {
            service.executar(658, vendedor, listOf(n), setOf(RegraLiberacaoContrato.FRETE_TROCA)) { "de novo" }
        }
        val mensagens = argumentCaptor<String>()
        verify(telegram, atLeastOnce()).send(mensagens.capture())
        assertTrue(mensagens.allValues.any { it.contains("usada no contrato 658") && it.contains("frete 7,20/sc") })
        assertTrue(mensagens.allValues.none { it.contains(n) }, "o nonce nunca vai para o Telegram")
    }

    @Test
    fun `gravacao que falha desfaz a reserva e o nonce continua valendo`() {
        val n = nonce()
        assertThrows<RuntimeException> {
            service.executar(658, vendedor, listOf(n), setOf(RegraLiberacaoContrato.FRETE_TROCA)) { throw RuntimeException("SAP fora") }
        }
        assertEquals(1, store.nonces.size)
        assertTrue(store.reservas.isEmpty())
        service.executar(658, vendedor, listOf(n), setOf(RegraLiberacaoContrato.FRETE_TROCA)) { "ok" }
    }

    @Test
    fun `nonce reservado por outra gravacao e recusado`() {
        val n = nonce()
        service.reservar(658, "V1", listOf(n), setOf(RegraLiberacaoContrato.FRETE_TROCA))
        val erro = assertThrows<IllegalStateException> {
            service.reservar(658, "V1", listOf(n), setOf(RegraLiberacaoContrato.FRETE_TROCA))
        }
        assertTrue(erro.message!!.contains("já está sendo usada"))
    }

    @Test
    fun `sem liberacao exigida nao toca no armazenamento`() {
        store.indisponivel = true
        assertEquals("ok", service.executar(658, vendedor, null, emptySet()) { "ok" })
    }

    @Test
    fun `armazenamento fora do ar falha fechado`() {
        val n = nonce()
        store.indisponivel = true
        assertThrows<LiberacaoIndisponivelException> {
            service.executar(658, vendedor, listOf(n), setOf(RegraLiberacaoContrato.FRETE_TROCA)) { "não pode" }
        }
        assertThrows<LiberacaoIndisponivelException> {
            service.registrarEmissao(RegraLiberacaoContrato.FRETE_TROCA, 658, janela, liberador, frete = java.math.BigDecimal.ONE)
        }
    }

    @Test
    fun `teto e vencimento do liberador vao para o nonce`() {
        val desconto = service.trocarCodigo(658, "DESCONTO_CONTRATO",
            codigo(RegraLiberacaoContrato.DESCONTO_CONTRATO, 658, limite = 20.0), vendedor)
        assertEquals(20.0, desconto.limite)

        val venc = LocalDate.of(2026, 12, 30)
        val inad = service.trocarCodigo(658, "INADIMPLENCIA_CONTRATO",
            codigo(RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO, 658, vencimento = venc), vendedor)
        assertEquals("2026-12-30", inad.vencimento)
    }

    @Test
    fun `frete aprovado vai para o nonce e desconto sem teto ou frete sem valor sao recusados`() {
        val frete = service.trocarCodigo(658, "FRETE_TROCA",
            codigo(RegraLiberacaoContrato.FRETE_TROCA, 658, frete = java.math.BigDecimal("30")), vendedor)
        assertEquals(0, java.math.BigDecimal("30").compareTo(frete.frete))
        assertEquals(0, java.math.BigDecimal("30").compareTo(store.nonces.values.single().frete))

        assertThrows<IllegalArgumentException> {
            service.registrarEmissao(RegraLiberacaoContrato.FRETE_TROCA, 658, janela, liberador)
        }
        assertThrows<IllegalArgumentException> {
            service.registrarEmissao(RegraLiberacaoContrato.DESCONTO_CONTRATO, 658, janela, liberador)
        }
        assertThrows<IllegalArgumentException> {
            service.registrarEmissao(RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO, 658, janela, liberador, frete = java.math.BigDecimal.ONE)
        }
    }

    @Test
    fun `quem gerou o codigo nao usa o proprio codigo`() {
        val proprio = Solicitante("L1", "Liberador", "SalePerson")
        val lib = Solicitante("L1", "Liberador", "SalePerson")
        val j = janela
        service.registrarEmissao(RegraLiberacaoContrato.FRETE_TROCA, 658, j, lib, frete = java.math.BigDecimal.ONE)
        val erro = assertThrows<IllegalArgumentException> {
            service.trocarCodigo(658, "FRETE_TROCA", otp.gerar("FRETE_TROCA", j, "658"), proprio)
        }
        assertTrue(erro.message!!.contains("gerado por você"))
        assertTrue(store.nonces.isEmpty())
    }

    private fun sso(empId: Int, vendedor: Int?, falhou: Boolean = false) = Solicitante.de(User((vendedor ?: empId).toString(), "Fulano",
        if (vendedor != null) UserOriginEnum.SalePerson else UserOriginEnum.EmployeesInfo, "f", bussinesPlace = listOf())
        .also { it.employeeId = empId; it.salesPersonCode = vendedor; it.vinculoVendedorFalhou = falhou })
    private fun interno(id: Int, origem: UserOriginEnum) = Solicitante.de(User("$id", "Fulano", origem, "f", bussinesPlace = listOf()))

    private fun usar(gerou: Solicitante, usa: Solicitante): LiberacaoEmitida {
        store.codigosUsados.clear()
        service.registrarEmissao(RegraLiberacaoContrato.FRETE_TROCA, 658, janela, gerou, frete = java.math.BigDecimal.ONE)
        return service.trocarCodigo(658, "FRETE_TROCA", otp.gerar("FRETE_TROCA", janela, "658"), usa)
    }

    @Test
    fun `a mesma pessoa com outro login nao usa o proprio codigo`() {
        service.colaboradores = mock<EmployeesInfoService>().also {
            whenever(it.getEmployeeIdBySalesPersonCode(45)).thenReturn(10)
            whenever(it.getEmployeeIdBySalesPersonCode(46)).thenReturn(11)
        }
        val comVendedor = sso(10, 45)
        val vendedorInterno = interno(45, UserOriginEnum.SalePerson)
        val colaboradorInterno = interno(10, UserOriginEnum.EmployeesInfo)
        listOf(comVendedor to vendedorInterno, comVendedor to colaboradorInterno, vendedorInterno to colaboradorInterno,
            sso(10, null) to comVendedor).flatMap { (a, b) -> listOf(a to b, b to a) }.forEach { (gerou, usa) ->
            val erro = assertThrows<IllegalArgumentException> { usar(gerou, usa) }
            assertTrue(erro.message!!.contains("gerado por você"), "$gerou -> $usa")
        }
        assertTrue(store.nonces.isEmpty())
        // outra pessoa, inclusive quando o numero de um e o codigo do outro
        usar(comVendedor, interno(46, UserOriginEnum.SalePerson))
        usar(comVendedor, interno(45, UserOriginEnum.EmployeesInfo))
    }

    @Test
    fun `sem saber quem e a pessoa nao se gera, troca nem usa codigo`() {
        val incerto = sso(10, null, falhou = true)
        assertThrows<IllegalStateException> {
            service.registrarEmissao(RegraLiberacaoContrato.FRETE_TROCA, 658, janela, incerto, frete = java.math.BigDecimal.ONE)
        }
        assertTrue(store.emissoes.isEmpty())
        assertThrows<IllegalStateException> { usar(liberador, incerto) }
        assertTrue(store.nonces.isEmpty() && store.falhasPor.isEmpty())

        // a liberacao obtida antes da falha tambem nao vale durante ela
        val nonce = usar(liberador, sso(10, null)).nonce
        val regras = setOf(RegraLiberacaoContrato.FRETE_TROCA)
        assertThrows<IllegalStateException> { service.executar(658, incerto, listOf(nonce), regras) { error("nao deve gravar") } }
        assertEquals("ok", service.executar(658, incerto, null, emptySet()) { "ok" })
        assertEquals("ok", service.executar(658, sso(10, null), listOf(nonce), regras) { "ok" })
    }

    @Test
    fun `falha ao ler o colaborador do vendedor recusa em vez de liberar`() {
        service.colaboradores = mock<EmployeesInfoService>().also {
            whenever(it.getEmployeeIdBySalesPersonCode(45)).thenThrow(IllegalStateException("SAP fora"))
        }
        val vendedorInterno = interno(45, UserOriginEnum.SalePerson)
        assertThrows<IllegalStateException> { usar(vendedorInterno, liberador) }
        // mais vezes que o teto de tentativas: a queda do SAP nao gasta nenhuma, nem da pessoa nem do contrato
        repeat(30) { assertThrows<PessoaNaoConfirmadaException> { usar(interno(10, UserOriginEnum.EmployeesInfo), vendedorInterno) } }
        assertTrue(store.nonces.isEmpty() && store.falhasPor.isEmpty())
    }

    @Test
    fun `mesmo id com origem diferente e outra pessoa e o nonce fica amarrado a origem`() {
        val colaborador = Solicitante("L1", "Colaborador", "EmployeesInfo")
        service.registrarEmissao(RegraLiberacaoContrato.FRETE_TROCA, 658, janela,
            Solicitante("L1", "Liberador", "SalePerson"), frete = java.math.BigDecimal.ONE)
        val emitida = service.trocarCodigo(658, "FRETE_TROCA", otp.gerar("FRETE_TROCA", janela, "658"), colaborador)
        assertEquals("EmployeesInfo:L1", store.nonces.values.single().usuario)

        // vendedor com o mesmo numero nao usa o nonce do colaborador
        val vendedorL1 = Solicitante("L1", "Vendedor", "SalePerson")
        assertThrows<LiberacaoNecessariaException> {
            service.reservar(658, vendedorL1.chave, listOf(emitida.nonce), setOf(RegraLiberacaoContrato.FRETE_TROCA))
        }
        service.reservar(658, colaborador.chave, listOf(emitida.nonce), setOf(RegraLiberacaoContrato.FRETE_TROCA))
    }

    @Test
    fun `vencimento de hoje no fuso do negocio vale mesmo depois das 21h (UTC ja e amanha)`() {
        // 2026-12-17T01:00Z = 2026-12-16 21:00 em Porto Velho
        service.clock = Clock.fixed(Instant.parse("2026-12-17T01:00:00Z"), ZoneOffset.UTC)
        service.registrarEmissao(RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO, 658, janela, liberador,
            vencimento = LocalDate.of(2026, 12, 16))
        assertThrows<IllegalArgumentException> {
            service.registrarEmissao(RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO, 658, janela, liberador,
                vencimento = LocalDate.of(2026, 12, 15))
        }
    }

    @Test
    fun `fuso do negocio e Porto Velho por padrao e configuravel`() {
        // 2026-12-17T03:30Z = 2026-12-16 23:30 em Porto Velho, ja 00:30 do dia 17 em Sao Paulo
        service.clock = Clock.fixed(Instant.parse("2026-12-17T03:30:00Z"), ZoneOffset.UTC)
        assertEquals(java.time.ZoneId.of("America/Porto_Velho"), service.zonaNegocio)
        service.registrarEmissao(RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO, 658, janela, liberador,
            vencimento = LocalDate.of(2026, 12, 16))

        val saoPaulo = LiberacaoContratoService(store, otp, mock(), 30, 5, 5, 10, 60, "America/Sao_Paulo")
            .also { it.clock = Clock.fixed(Instant.parse("2026-12-17T03:30:00Z"), ZoneOffset.UTC) }
        assertThrows<IllegalArgumentException> {
            saoPaulo.registrarEmissao(RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO, 658, janela, liberador,
                vencimento = LocalDate.of(2026, 12, 16))
        }
    }

    @Test
    fun `parametros fora da regra sao recusados`() {
        assertThrows<IllegalArgumentException> {
            service.registrarEmissao(RegraLiberacaoContrato.FRETE_TROCA, 658, janela, liberador, limite = 10.0, frete = java.math.BigDecimal.ONE)
        }
        assertThrows<IllegalArgumentException> {
            service.registrarEmissao(RegraLiberacaoContrato.DESCONTO_CONTRATO, 658, janela, liberador, limite = 120.0)
        }
        assertThrows<IllegalArgumentException> {
            service.registrarEmissao(RegraLiberacaoContrato.INADIMPLENCIA_CONTRATO, 658, janela, liberador,
                vencimento = LocalDate.of(2026, 12, 1))
        }
    }

    @Test
    fun `solicitacao avisa sem repetir em sequencia e limpa o detalhe`() {
        service.solicitar(658, 2, "FRETE_TROCA", "frete 7,20/sc\n<b>x</b>", vendedor)
        val msg = argumentCaptor<String>()
        verify(telegram).send(msg.capture())
        assertTrue(msg.firstValue.contains("contrato 658") && msg.firstValue.contains("filial 2"))
        assertFalse(msg.firstValue.contains("\n") || msg.firstValue.contains("<"))
        assertThrows<IllegalStateException> { service.solicitar(658, 2, "FRETE_TROCA", null, vendedor) }
    }

    @Test
    fun `cancelar apaga o nonce ativo`() {
        val n = nonce()
        service.cancelar(658, "FRETE_TROCA", vendedor)
        assertTrue(service.disponiveis(658, "V1", listOf(n)).isEmpty())
    }
    @Test
    fun `nome de login cpf nao vai para detalhe da liberacao`() {
        val historico = br.andrew.sap.services.rastreio.HistoricoDeTeste()
        service.historico = historico.service
        val cpf = "12345678900"
        val liberacao = Liberacao(658, cpf, "FRETE_TROCA", "TROCA", "", "", cpf, cpf)
        val reserva = ReservaLiberacao("token", 658, mapOf("hash" to liberacao))
        org.springframework.security.core.context.SecurityContextHolder.getContext().authentication =
            br.andrew.sap.model.authentication.User("7", cpf, br.andrew.sap.model.authentication.UserOriginEnum.SalePerson,
                cpf, bussinesPlace = listOf())
        try {
            service.consumir(reserva, cpf)
            assertFalse(historico.linhas().single().U_Detalhe!!.contains(cpf))
        } finally { org.springframework.security.core.context.SecurityContextHolder.clearContext() }
    }


    @Test
    fun `nomes de quem pediu e de quem liberou que contem o login ou CPF saem neutros no detalhe e na resposta do historico`() {
        val historico = br.andrew.sap.services.rastreio.HistoricoDeTeste()
        service.historico = historico.service
        val liberadorCpf = Solicitante("9", "Joao 987.654.321-00", origem = "EmployeesInfo", login = "98765432100")
        val vendedoraCpf = Solicitante("19", "Maria 12345678900", origem = "SalePerson", login = "12345678900")
        val vendedoraLogin = Solicitante("18", "Ana ana.vendas", origem = "SalePerson", login = "ana.vendas")
        listOf(vendedoraCpf, vendedoraLogin).forEachIndexed { i, quem ->
            val contrato = 700 + i
            service.registrarEmissao(RegraLiberacaoContrato.FRETE_TROCA, contrato, janela, liberadorCpf, null, null,
                java.math.BigDecimal("7.20"))
            val n = service.trocarCodigo(contrato, "FRETE_TROCA", otp.gerar("FRETE_TROCA", janela, contrato.toString()), quem).nonce
            service.executar(contrato, quem, listOf(n), setOf(RegraLiberacaoContrato.FRETE_TROCA)) { "ok" }
        }
        val linhas = historico.linhas().filter { it.U_Tipo == "LIBERACAO_USADA" }
        assertEquals(2, linhas.size)
        linhas.forEach { linha ->
            val detalhe = linha.U_Detalhe!!
            listOf("12345678900", "123.456.789", "987.654.321-00", "98765432100", "ana.vendas").forEach {
                assertFalse(detalhe.contains(it, ignoreCase = true), "gravado: $detalhe")
            }
            assertTrue(detalhe.contains("liberada por Usuário do portal (E9)"), detalhe)
            val resposta = br.andrew.sap.services.rastreio.EventoContratoDto.de(linha, admin = false).detalhe!!
            assertTrue(resposta.contains("Regra FRETE_TROCA") && resposta.contains("Usuário do portal (V"), resposta)
            assertFalse(resposta.contains("12345678900") || resposta.contains("ana.vendas"), resposta)
        }
    }
}
