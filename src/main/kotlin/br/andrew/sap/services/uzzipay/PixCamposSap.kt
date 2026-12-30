package br.andrew.sap.services.uzzipay

import br.andrew.sap.services.odbc.OdbcClient
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service

@Service
class PixCamposSap(private val odbc: OdbcClient) {
    private val logger = LoggerFactory.getLogger(PixCamposSap::class.java)
    private var confirmado = false

    @Synchronized
    fun exigir() {
        if (confirmado) return
        for ((tabela, campo) in CAMPOS) {
            try {
                odbc.consultar("SELECT \"$campo\" FROM \"$tabela\" WHERE 1 = 0", emptyMap(), 1)
            } catch (e: Exception) {
                logger.error("Geração de PIX bloqueada. Não foi possível validar {}.{} no SAP: {}",
                    tabela, campo, detalheFalhaPix(e))
                throw IllegalStateException("Não foi possível confirmar os campos necessários para gerar PIX no SAP. Solicite a verificação da configuração.")
            }
        }
        confirmado = true
    }

    private companion object {
        val CAMPOS = listOf("INV6" to "U_pix_consulta_final", "DPI6" to "U_pix_consulta_final",
            "INV6" to "U_pix_conciliacao", "DPI6" to "U_pix_conciliacao",
            "ODPI" to "U_pix_expira_em")
    }
}
