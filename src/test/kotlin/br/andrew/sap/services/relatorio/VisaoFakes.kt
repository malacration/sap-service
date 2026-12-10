package br.andrew.sap.services.relatorio

import br.andrew.sap.model.relatorio.RelatorioVisao
import br.andrew.sap.model.relatorio.RelatorioVisaoPreferencia

fun RelatorioVisao.copia() = RelatorioVisao(Code, Name, U_Relatorio, U_Dono, U_DonoNome, U_Visib, U_CopiaDe, U_Versao, U_Alterado, U_Config)

/** UDO em memoria: faz o que o SAP faz (chave duplicada no create, listagem sem config, PATCH parcial) sem sair da JVM. */
class RepositorioEmMemoria : RelatorioVisaoRepositorio {
    val linhas = LinkedHashMap<String, RelatorioVisao>()
    var duplicadasNoProximoCreate = 0
    var criacoes = 0

    /** Cada PATCH que chegou: Code + exatamente os campos enviados. */
    val atualizacoes = mutableListOf<Pair<String, Map<String, Any?>>>()

    /** Quantas consultas ao SAP foram feitas (buscar/listar): prova que Code invalido nao chega a consultar. */
    var consultas = 0

    override fun buscar(code: String): RelatorioVisao? {
        consultas++
        return linhas[code]?.copia()
    }

    override fun listarDoDono(relatorio: String, dono: String): List<RelatorioVisao> {
        consultas++
        return linhas.values.filter { it.U_Relatorio == relatorio && it.U_Dono == dono }.map { it.copia().also { c -> c.U_Config = null } }
    }

    override fun listarPublicas(relatorio: String, limite: Int): Listagem {
        consultas++
        val todas = linhas.values.filter { it.U_Relatorio == relatorio && it.U_Visib == "U" }.map { it.copia().also { c -> c.U_Config = null } }
        return Listagem(todas.take(limite), todas.size > limite)
    }

    override fun criar(entidade: RelatorioVisao) {
        val code = entidade.Code!!
        if (duplicadasNoProximoCreate > 0) {
            duplicadasNoProximoCreate--
            throw RelatorioVisaoDuplicadaException(IllegalStateException("-2035 - already exists"))
        }
        if (linhas.containsKey(code)) throw RelatorioVisaoDuplicadaException(IllegalStateException("-2035 - already exists"))
        criacoes++
        linhas[code] = entidade.copia()
    }

    override fun atualizar(code: String, campos: Map<String, Any?>) {
        val e = linhas[code] ?: error("update de linha que nao existe: $code")
        atualizacoes += code to campos
        for ((campo, valor) in campos) {
            when (campo) {
                "Name" -> e.Name = valor as String?
                "U_Visib" -> e.U_Visib = valor as String?
                "U_Config" -> e.U_Config = valor as String?
                "U_Versao" -> e.U_Versao = valor as Int?
                "U_Alterado" -> e.U_Alterado = valor as String?
                else -> error("campo inesperado no PATCH: $campo")
            }
        }
    }

    override fun remover(code: String) {
        linhas.remove(code)
    }
}

class PadroesEmMemoria : RelatorioVisaoPadraoRepositorio {
    val linhas = LinkedHashMap<String, RelatorioVisaoPreferencia>()

    private fun RelatorioVisaoPreferencia.copia() = RelatorioVisaoPreferencia(Code, Name, U_Relatorio, U_Dono, U_Visao)

    override fun buscar(code: String) = linhas[code]?.copia()

    override fun criar(entidade: RelatorioVisaoPreferencia) {
        if (linhas.containsKey(entidade.Code!!)) throw RelatorioVisaoDuplicadaException(IllegalStateException("-2035 - already exists"))
        linhas[entidade.Code!!] = entidade.copia()
    }

    override fun atualizar(code: String, campos: Map<String, Any?>) {
        val e = linhas[code] ?: error("update de preferencia que nao existe: $code")
        for ((campo, valor) in campos) {
            when (campo) {
                "U_Visao" -> e.U_Visao = valor as String?
                else -> error("campo inesperado no PATCH da preferencia: $campo")
            }
        }
    }

    override fun remover(code: String) {
        linhas.remove(code)
    }
}
