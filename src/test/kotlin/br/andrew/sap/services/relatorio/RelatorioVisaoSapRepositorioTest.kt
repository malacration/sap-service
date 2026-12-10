package br.andrew.sap.services.relatorio

import br.andrew.sap.model.exceptions.SapGenericException
import br.andrew.sap.model.relatorio.RelatorioVisao
import br.andrew.sap.model.sap.sistema.ErrorMsg
import br.andrew.sap.model.sap.sistema.SapError
import br.andrew.sap.model.sap.sistema.SapMessage
import br.andrew.sap.infrastructure.odata.OData
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.mock

class RelatorioVisaoSapRepositorioTest {

    private fun repo(erro: Throwable) = object : RelatorioVisaoSapRepositorio(mock(), mock(), mock()) {
        var criou = 0
        override fun save(entry: RelatorioVisao): OData {
            criou++
            throw erro
        }
    }

    private fun sapError(codigo: String, texto: String) = SapGenericException(SapError(ErrorMsg(codigo, SapMessage("en-us", texto))))

    @Test
    fun `chave repetida do SAP no create vira excecao de duplicada`() {
        val original = sapError("-2035", "1320000140 - Duplicate key value")
        val ex = assertThrows<RelatorioVisaoDuplicadaException> { repo(original).gravar(RelatorioVisao(Code = "c"), existe = false) }
        assertTrue(ex.cause === original)
    }

    @Test
    fun `qualquer outro erro do SAP no create sobe como veio`() {
        val original = sapError("-1000", "Sessao expirada")
        val r = repo(original)
        val ex = assertThrows<SapGenericException> { r.gravar(RelatorioVisao(Code = "c"), existe = false) }
        assertTrue(ex === original)
        assertEquals(1, r.criou)
    }
}
