package br.andrew.sap.infrastructure.configurations.softexpert

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Os diagnosticos do HttpClient do JDK sao lidos uma vez por JVM, entao cada cenario roda em uma
 * JVM filha ([JdkDiagnosticsProbe]) com a system property na linha de comando, contra um servidor
 * HTTP local. stdout e stderr da filha sao capturados juntos.
 */
class JdkHttpClientDiagnosticsTest {

    private val fakeKey = "fake-probe-api-key-0123456789"
    private val fakePassword = "fake-probe-password-987"
    private val basicB64 = Base64.getEncoder().encodeToString("probe-user:$fakePassword".toByteArray())

    private class Run(val exit: Int, val output: String)

    private fun probe(mode: String, secret: String, vararg jvmProps: String): Run {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val command = listOf(java, "-Xmx128m", *jvmProps, "-cp", System.getProperty("java.class.path"),
            JdkDiagnosticsProbe::class.java.name, mode, secret)
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "JVM filha nao terminou")
        return Run(process.exitValue(), output)
    }

    private fun assertNoSecret(run: Run) {
        assertFalse(run.output.contains(fakeKey), "API key na saida da JVM filha")
        assertFalse(run.output.contains(fakePassword), "senha na saida da JVM filha")
        assertFalse(run.output.contains(basicB64), "Basic na saida da JVM filha")
    }

    @Test
    fun `controle - sem a guarda o diagnostico headers do JDK vaza o Authorization`() {
        val run = probe("raw", fakeKey, "-D${JdkHttpClientDiagnostics.LOG}=headers")
        assertEquals(0, run.exit, run.output)
        assertTrue(run.output.contains(fakeKey), "o teste nao capturaria o vazamento")
    }

    @Test
    fun `controle - sem diagnostico os dois modos enviam a requisicao sem logar segredo`() {
        listOf("key" to fakeKey, "basic" to fakePassword).forEach { (mode, secret) ->
            val run = probe(mode, secret)
            assertEquals(0, run.exit, "modo $mode: ${run.output}")
            assertTrue(run.output.contains("PROBE-SENT"))
            assertNoSecret(run)
        }
    }

    @Test
    fun `com diagnostico do JDK ligado a aplicacao nao sobe, em API key e em Basic, sem vazar segredo`() {
        listOf(
            "-D${JdkHttpClientDiagnostics.LOG}=headers",
            "-D${JdkHttpClientDiagnostics.LOG}=all",
            "-D${JdkHttpClientDiagnostics.DEBUG}=true",
            "-D${JdkHttpClientDiagnostics.HPACK_DEBUG}=true",
        ).forEach { prop ->
            listOf("key" to fakeKey, "basic" to fakePassword).forEach { (mode, secret) ->
                val run = probe(mode, secret, prop)
                assertEquals(2, run.exit, "$prop modo $mode: ${run.output}")
                assertTrue(run.output.contains("PROBE-REFUSED Diagnostico do HttpClient do JDK ligado"), run.output)
                assertFalse(run.output.contains("PROBE-SENT"))
                assertNoSecret(run)
            }
        }
    }

    @Test
    fun `propriedades vazias ou false sao seguras e a mensagem nao traz o valor`() {
        assertEquals(emptyList<String>(), JdkHttpClientDiagnostics.enabled { null })
        assertEquals(emptyList<String>(), JdkHttpClientDiagnostics.enabled { " " })
        assertEquals(emptyList<String>(), JdkHttpClientDiagnostics.enabled { "false" })
        assertEquals(JdkHttpClientDiagnostics.PROPERTIES, JdkHttpClientDiagnostics.enabled { "errors" })
        val ex = assertThrows<IllegalStateException> {
            JdkHttpClientDiagnostics.requireDisabled { if (it == JdkHttpClientDiagnostics.LOG) "headers,valor-x" else null }
        }
        assertTrue(ex.message!!.contains(JdkHttpClientDiagnostics.LOG))
        assertFalse(ex.message!!.contains("valor-x"))
    }
}
