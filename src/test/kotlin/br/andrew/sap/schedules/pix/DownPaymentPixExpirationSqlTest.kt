package br.andrew.sap.schedules.pix

import br.andrew.sap.model.dto.InstallmentPixConsulta
import br.andrew.sap.model.dto.PixConsultaIncompativelException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.nio.file.Path

class DownPaymentPixExpirationSqlTest {

    @Test
    fun `nao seleciona adiantamentos de contrato de venda futura`() {
        val sql = Files.readString(
            Path.of("src/main/resources/views/down-payment-installment-pix-expirado.sql")
        )

        assertTrue(sql.contains("dpi.\"U_venda_futura\" IS NULL"))
    }
    @Test
    fun `views do Service Layer nao usam CASE`() {
        val case = Regex("""\bCASE\b""", RegexOption.IGNORE_CASE)
        val invalidas = Files.walk(Path.of("src/main/resources/views")).use { caminhos ->
            caminhos.filter { Files.isRegularFile(it) && it.toString().endsWith(".sql") }
                .filter { case.containsMatchIn(Files.readString(it)) }
                .toList()
        }
        assertTrue(invalidas.isEmpty(), invalidas.joinToString())
    }

    @Test
    fun `somente base de pedido de venda define a trava do pedido`() {
        val linha = mapOf("DocEntry" to 10, "InstallmentId" to 1, "Contrato" to 5, "PixDocEntryBase" to 20)
        val pedido = InstallmentPixConsulta.lerAdiantamento(linha + ("PixDocTypeBase" to 17), "consulta-teste")
        val outro = InstallmentPixConsulta.lerAdiantamento(linha + ("PixDocTypeBase" to 14), "consulta-teste")
        val avulso = InstallmentPixConsulta.lerAdiantamento(
            linha + mapOf("PixDocEntryBase" to null, "PixDocTypeBase" to null), "consulta-teste"
        )

        assertEquals(20, pedido.pedido)
        assertEquals(5, pedido.contrato)
        assertNull(outro.pedido)
        assertNull(avulso.pedido)
    }

    @Test
    fun `retorno da consulta antiga nao vira adiantamento avulso`() {
        val linha = mapOf("DocEntry" to 10, "InstallmentId" to 1, "Pedido" to 20)
        val erro = assertThrows<PixConsultaIncompativelException> {
            InstallmentPixConsulta.lerAdiantamento(linha, "down-payment-installment-pix-expirado.sql")
        }
        assertTrue(erro.message.orEmpty().contains("PixDocEntryBase, PixDocTypeBase"))
    }
}
