package br.andrew.sap.schedules.futura

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

class ContratoVendaFuturaStatusSqlTest {

    @Test
    fun `finalizacao financeira considera contratos abertos e entregues`() {
        val sql = Files.readString(
            Path.of("src/main/resources/odbc/contrato-financeiramente-concluido.sql")
        )

        assertTrue(sql.contains("vf.\"U_status\" IN ('aberto', 'entregue')"))
        assertTrue(sql.contains("(:contrato = 0 OR vf.\"DocEntry\" = :contrato)"), "0 lista todos os candidatos")
    }

    @Test
    fun `finalizacao financeira soma so a perda de spread valida e ignora devolucao cancelada`() {
        val sql = Files.readString(Path.of("src/main/resources/odbc/contrato-financeiramente-concluido.sql"))

        assertTrue(sql.contains("""LIKE 'Ajuste de spread na baixa manual%| Cont ' || entrega."U_venda_futura" || ' |%'"""), "DocNum se repete")
        assertTrue(sql.contains("""l."ShortName" = entrega."CardCode" AND l."BPLId" = entrega."BPLId""""))
        assertTrue(sql.contains("""NOT EXISTS (SELECT 1 FROM OJDT r WHERE r."StornoToTr" = j."TransId")"""))
        assertTrue(sql.contains("""LIKE 'Estorno lanc ' || j."TransId" || ' NF %'"""), "estorno da devolucao pelo portal")
        assertTrue(sql.contains("""devolucao."CANCELED" = 'N'"""))
    }

    @Test
    fun `credito do cliente parado no adiantamento, nem que seja um centavo, impede concluir`() {
        val sql = Files.readString(Path.of("src/main/resources/odbc/contrato-financeiramente-concluido.sql"))

        assertTrue(sql.contains("""credito."DocTotal" > IFNULL(credito."DpmAppl", 0)"""))
        assertTrue(sql.contains("""linha."BaseType" = 203 AND linha."BaseEntry" = credito."DocEntry"""), "o devolvido nao conta")
    }

    @Test
    fun `status entregue considera apenas contratos abertos com entrega`() {
        val sql = Files.readString(
            Path.of("src/main/resources/views/contrato-vf/entrega-finalizada.sql")
        )

        assertTrue(sql.contains("vf.\"U_status\" = 'aberto'"))
        assertTrue(sql.contains("nota.\"U_venda_futura\" = vf.\"DocEntry\""))
        assertTrue(sql.contains("nota.\"CANCELED\" = 'N'"))
    }
}
