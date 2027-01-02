package br.andrew.sap.schedules.futura

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager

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
        assertNull(saldoAposReentrega(creditoUsado = "39.99"))
    }

    @Test
    fun `reentrega com credito de devolucao conclui pelo valor da apropriacao original`() {
        val saldo = requireNotNull(saldoAposReentrega())
        assertEquals(0, saldo.apropriado.compareTo(BigDecimal("100")))
        assertTrue(saldo.cobre(BigDecimal("100")))
    }

    @Test
    fun `saque acima do total em adiantamento normal impede concluir`() {
        val saldo = requireNotNull(saldoAposReentrega(saqueNormal = "100.01"))
        assertEquals(0, saldo.apropriado.compareTo(BigDecimal("100.01")))
        assertFalse(saldo.cobre(BigDecimal("100")))
    }

    @Test
    fun `contrato com saques apenas de credito de devolucao nao e candidato com zero`() {
        assertNull(saldoAposReentrega(saqueNormal = null))
    }

    private fun saldoAposReentrega(saqueNormal: String? = "100", creditoUsado: String = "40"): SaldoFinanceiro? =
        DriverManager.getConnection("jdbc:h2:mem:").use { db ->
            db.createStatement().use { stm ->
                stm.execute("""CREATE TABLE "@AR_CONTRATO_FUTURO" ("DocEntry" INT, "U_status" VARCHAR)""")
                stm.execute("""CREATE TABLE OINV ("DocEntry" INT, "DocNum" INT, "U_venda_futura" INT, "U_entrega_vf" VARCHAR,
                    "CANCELED" VARCHAR, "CardCode" VARCHAR, "BPLId" INT, "ObjType" INT)""")
                stm.execute("""CREATE TABLE OJDT ("TransId" INT, "Ref1" VARCHAR, "TransCode" VARCHAR, "Memo" VARCHAR, "StornoToTr" INT)""")
                stm.execute("""CREATE TABLE JDT1 ("TransId" INT, "ShortName" VARCHAR, "BPLId" INT, "Credit" DECIMAL(12,2), "Debit" DECIMAL(12,2))""")
                stm.execute("""CREATE TABLE INV9 ("DocEntry" INT, "BaseAbs" INT, "DrawnSum" DECIMAL(12,2))""")
                stm.execute("""CREATE TABLE ODPI ("DocEntry" INT, "U_venda_futura" INT, "DocStatus" VARCHAR, "CANCELED" VARCHAR,
                    "DocTotal" DECIMAL(12,2), "DpmAppl" DECIMAL(12,2), "U_TX_DocEntryRef" INT, "U_TX_DocTypeRef" INT)""")
                stm.execute("""CREATE TABLE ORIN ("DocEntry" INT, "CANCELED" VARCHAR, "U_venda_futura" INT)""")
                stm.execute("""CREATE TABLE RIN1 ("DocEntry" INT, "BaseEntry" INT, "BaseType" INT)""")
                stm.execute("""INSERT INTO "@AR_CONTRATO_FUTURO" VALUES (1, 'entregue')""")
                stm.execute("""INSERT INTO OINV ("DocEntry", "DocNum", "U_venda_futura", "U_entrega_vf", "CANCELED", "ObjType")
                    VALUES (10, 10, 1, '1', 'N', 13), (20, 20, 1, '1', 'N', 13)""")
                stm.execute("INSERT INTO ORIN VALUES (30, 'N', 1)")
                stm.execute("INSERT INTO RIN1 VALUES (30, 10, 13)")
                stm.execute("INSERT INTO ODPI VALUES (100, 1, 'C', 'N', 100, 100, NULL, NULL), (200, 1, 'C', 'N', 40, $creditoUsado, 30, NULL)")
                stm.execute("INSERT INTO INV9 VALUES (10, 100, 40), (20, 200, $creditoUsado)")
                if (saqueNormal != null) stm.execute("INSERT INTO INV9 VALUES (20, 100, $saqueNormal)")

                val sql = Files.readString(Path.of("src/main/resources/odbc/contrato-financeiramente-concluido.sql"))
                    .replace(":contrato", "1")
                    .replace("""TO_NVARCHAR(entrega."DocNum")""", """CAST(entrega."DocNum" AS VARCHAR)""")
                stm.executeQuery(sql).use { rs ->
                    if (rs.next()) SaldoFinanceiro(rs.getBigDecimal("apropriado"), rs.getBigDecimal("perda")) else null
                }
            }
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
