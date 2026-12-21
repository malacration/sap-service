package br.andrew.sap.services.comercial.devolucao.v2

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/** Linhas como as de HMG (contrato 627, NF 75656; contrato 390, NF 75633; spread NF 71888). */
class PlanoApropriacaoTest {

    private fun ap(docEntry: Int = 273737, transId: Int = 1533478, valor: String = "-1250") =
        LinhaPlanoApropriacao("APROPRIACAO", docEntry = docEntry, docNum = "75657", data = "2026-11-06", transId = transId, valor = BigDecimal(valor))
    private fun saque(ap: Int = 273737, odpi: Int = 13933, valor: String = "1250") =
        LinhaPlanoApropriacao("SAQUE", docEntry = ap, docNum = "6035", linha = 0, valor = BigDecimal(valor), adiantamento = odpi)
    private fun recon(transId: Int, linha: Int, papel: String, valor: String, credito: Boolean, recon: Int = 508785) =
        LinhaPlanoApropriacao("RECON", transId = transId, linha = linha, recon = recon, valor = BigDecimal(valor), credito = credito, papel = papel)
    private val aberto = LinhaPlanoApropriacao("PERIODO", data = "2026-12-18", texto = "N")

    private fun simples() = listOf(ap(), saque(), recon(1533472, 1, "VFET", "1250", false), recon(1533478, 0, "APROPRIACAO", "1250", true), aberto)

    private fun codigos(p: PlanoApropriacao) = p.bloqueios.map { it.codigo }

    @Test
    fun `nota nao apropriada sem conciliacao na redutora`() {
        val p = PlanoApropriacao.de(listOf(aberto), 1533472, "VFET")
        assertEquals(SituacaoApropriacao.NAO_APROPRIADA, p.situacao)
        assertTrue(p.bloqueios.isEmpty())
        assertEquals(BigDecimal("0.00"), p.valorLiberado)
        assertNull(p.apropriacao)
    }

    @Test
    fun `apropriada simples libera o saque inteiro`() {
        val p = PlanoApropriacao.de(simples(), 1533472, "VFEC")
        assertEquals(SituacaoApropriacao.APROPRIADA, p.situacao)
        assertTrue(p.bloqueios.isEmpty(), p.bloqueios.toString())
        assertEquals(508785, p.reconRedutora)
        assertEquals(BigDecimal("1250.00"), p.valorLiberado)
        assertEquals(BigDecimal("1250"), p.apropriacao!!.valor)
        assertTrue(p.extras.isEmpty())
    }

    @Test
    fun `spread e sobra viram extras a estornar e o estornado de devolucao anterior nao`() {
        val linhas = simples() + recon(1525192, 1, "SPREAD", "0.01", true) + recon(1525100, 0, "SOBRA", "0.05", false) +
            recon(1525300, 0, "SOBRA", "0.03", false) + recon(1537900, 1, "ESTORNO", "0.03", true) +
            LinhaPlanoApropriacao("ESTORNO", transId = 1537900, texto = "1525300")
        val p = PlanoApropriacao.de(linhas, 1533472, "VFEC")
        // estorno dos extras ainda nao provado em HMG: bloqueia (so ele)
        assertEquals(listOf("EXTRA_NAO_VALIDADO"), p.bloqueios.map { it.codigo }, p.bloqueios.toString())
        assertTrue("1525100" in p.bloqueios.single().mensagem && "1525192" in p.bloqueios.single().mensagem)
        assertEquals(listOf(1525100, 1525192), p.extras.map { it.transId }.sorted())
        assertEquals("SPREAD", p.extras.single { it.transId == 1525192 }.tipo)
    }

    @Test
    fun `vfdv de devolucao anterior na conciliacao e aceito`() {
        val linhas = simples() + recon(1537811, 0, "VFDV", "375", true) +
            LinhaPlanoApropriacao("DEVOLUCAO", docEntry = 326673, docNum = "3177", valor = BigDecimal("375"), texto = "op-1")
        val p = PlanoApropriacao.de(linhas, 1533472, "VFEC")
        assertTrue(p.bloqueios.isEmpty(), p.bloqueios.toString())
        assertEquals(BigDecimal("375.00"), p.totalDevolvido)
    }

    @Test
    fun `duas apropriacoes ativas bloqueiam`() {
        val p = PlanoApropriacao.de(simples() + ap(273800, 1533999), 1533472, "VFEC")
        assertTrue("APROPRIACAO_MULTIPLA" in codigos(p))
    }

    @Test
    fun `VFEC sem apropriacao e apropriacao com VFET bloqueiam`() {
        assertTrue("APROPRIACAO_INCONSISTENTE" in codigos(PlanoApropriacao.de(listOf(aberto), 1533472, "VFEC")))
        assertTrue("APROPRIACAO_INCONSISTENTE" in codigos(PlanoApropriacao.de(simples(), 1533472, "VFET")))
    }

    @Test
    fun `apropriacao fora de conciliacao unica com o VFET bloqueia`() {
        val semRecon = listOf(ap(), saque(), aberto)
        assertTrue("CONCILIACAO_REDUTORA" in codigos(PlanoApropriacao.de(semRecon, 1533472, "VFEC")))
        val duas = simples() + recon(1533478, 0, "APROPRIACAO", "1", true, recon = 600000)
        assertTrue("CONCILIACAO_REDUTORA" in codigos(PlanoApropriacao.de(duas, 1533472, "VFEC")))
    }

    @Test
    fun `nao apropriada com conciliacao na redutora bloqueia`() {
        val linhas = listOf(recon(1533472, 1, "VFET", "1250", false, recon = 1), recon(1537811, 0, "VFDV", "1250", true, recon = 1), aberto)
        assertTrue("CONCILIACAO_REDUTORA" in codigos(PlanoApropriacao.de(linhas, 1533472, "VFET")))
    }

    @Test
    fun `membro desconhecido ou do lado errado bloqueia`() {
        assertTrue("CONCILIACAO_INESPERADA" in codigos(PlanoApropriacao.de(simples() + recon(99, 0, "OUTRO", "1", true), 1533472, "VFEC")))
        assertTrue("CONCILIACAO_INESPERADA" in codigos(PlanoApropriacao.de(simples() + recon(98, 0, "SOBRA", "1", true), 1533472, "VFEC")))
    }

    @Test
    fun `recredito legado e periodo fechado bloqueiam`() {
        val legado = PlanoApropriacao.de(simples() + LinhaPlanoApropriacao("LEGADO", transId = 1486988, papel = "AROU"), 1533472, "VFEC")
        assertTrue("RECREDITO_LEGADO" in codigos(legado))
        val fechado = PlanoApropriacao.de(listOf(LinhaPlanoApropriacao("PERIODO", data = "2026-11-06", texto = "C")), 1533472, "VFET")
        assertTrue("PERIODO_FECHADO" in codigos(fechado))
        assertTrue("PERIODO_FECHADO" in codigos(PlanoApropriacao.de(listOf(), 1533472, "VFET")))
    }

    @Test
    fun `estado muda quando o saque ou a conciliacao mudam`() {
        val base = PlanoApropriacao.de(simples(), 1533472, "VFEC")
        val outroSaque = PlanoApropriacao.de(listOf(ap(), saque(valor = "1249.99"), recon(1533472, 1, "VFET", "1250", false),
            recon(1533478, 0, "APROPRIACAO", "1250", true), aberto), 1533472, "VFEC")
        assertNotEquals(base.estado(), outroSaque.estado())
        assertEquals(base.estado(), PlanoApropriacao.de(simples().reversed(), 1533472, "VFEC").estado())
        assertEquals(32, PlanoApropriacao.hash(base.estado()).length)
        assertFalse(base.estado().contains("CLI"))
    }

    @Test
    fun `linha da consulta vira o tipo`() {
        val l = LinhaPlanoApropriacao.de(mapOf("Origem" to "RECON", "TransId" to 1533472, "Linha" to 1, "Recon" to 511083,
            "Valor" to 1250.0, "Credito" to "D", "Papel" to "VFET", "DocEntry" to 1533472))
        assertEquals(false, l.credito)
        assertEquals(511083, l.recon)
        assertEquals("VFET", l.papel)
    }
}
