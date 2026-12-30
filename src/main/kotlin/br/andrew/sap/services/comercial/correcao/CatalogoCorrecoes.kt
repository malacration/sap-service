package br.andrew.sap.services.comercial.correcao

import br.andrew.sap.infrastructure.json.JacksonMappers
import jakarta.annotation.PostConstruct
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.core.io.ClassPathResource
import org.springframework.stereotype.Component

/** Documento de um [ContratoExcluido]. [tipo]: NOTA (OINV), ORIN ou ODPI. */
data class DocumentoExcluido(val tipo: String, val docEntry: Int, val docNum: String)

/**
 * Contrato que depende da decisao de uma pessoa: nada aqui e corrigido pela tela, so fica fora das rotinas automaticas.
 * Ate a decisao ser registrada, tambem recusa retirada e troca ([BloqueioDecisaoContrato]).
 *
 * [manterStatus]: o usuario decidiu que a situacao do contrato fica como esta, mesmo sem nada entregue; nem a rotina de situacao
 * nem uma devolucao a mudam, e isso continua depois que o contrato sai daqui por decisao registrada.
 *
 * [resolvidoPor] = id da correcao da lista que E a decisao: o contrato fica bloqueado do mesmo jeito e sai quando ela termina, sem
 * mais nada para um admin registrar.
 *
 * [mantidoFora]: a decisao do usuario foi nao mexer. Fica fora das rotinas para sempre: nao ha decisao a registrar, e nenhuma libera.
 */
data class ContratoExcluido(val contrato: Int, val motivo: String, val documentos: List<DocumentoExcluido>, val resolvidoPor: String? = null,
                            val manterStatus: Boolean = false, val mantidoFora: Boolean = false)

/** Arquivo de resources/correcao: as correcoes e os contratos excluidos de UMA empresa do SAP. */
data class ListaCorrecoes(val empresa: String, val levantamento: String, val itens: List<CorrecaoPendencia>,
                          val excluidos: List<ContratoExcluido>)

/**
 * Lista fixa e versionada das correcoes: so o que esta aqui pode ser corrigido, e so na empresa do proprio arquivo.
 * Producao e homologacao ficam no mesmo servidor, entao a empresa conectada (companyDB) escolhe o arquivo e e conferida contra
 * o conteudo dele; empresa sem arquivo lanca erro, e as rotinas que consultam a lista param.
 */
@Component
class CatalogoCorrecoes(@Value("\${sap.service.layer.companyDB:}") private val empresa: String) {
    /**
     * Empresa em branco ou desconhecida (producao renomeada, por exemplo) nao vira "sem correcao": lanca, para as rotinas nao
     * mexerem no que a lista protege. Maiuscula e espaco nao mudam a empresa.
     */
    private val lista: ListaCorrecoes by lazy {
        val (nome, arquivo) = arquivos.entries.singleOrNull { it.key.equals(empresa.trim(), ignoreCase = true) } ?: error(SEM_LISTA.format(empresa))
        carregar(arquivo, nome)
    }
    val itens: List<CorrecaoPendencia> get() = lista.itens
    val excluidos: List<ContratoExcluido> get() = lista.excluidos

    private val contratos: Set<Int> by lazy { (itens.map { it.contrato } + excluidos.map { it.contrato }).toSet() }
    private val notas: Map<Int, Set<Int>> by lazy { donos("NOTA") { it.notas } }
    private val devolucoes: Map<Int, Set<Int>> by lazy { donos("ORIN") { item -> item.esperado.documentos("ORIN").map { it.docEntry } } }

    /** Trocado so nos testes de arquivo ausente ou invalido. */
    internal val arquivos: Map<String, String> get() = ARQUIVOS

    /** Documento -> contratos que o listam, como correcao ou como excluido. */
    private fun donos(tipo: String, daCorrecao: (CorrecaoPendencia) -> List<Int>): Map<Int, Set<Int>> =
        (itens.flatMap { item -> daCorrecao(item).map { it to item.contrato } } +
            excluidos.flatMap { e -> e.documentos.filter { it.tipo == tipo }.map { it.docEntry to e.contrato } })
            .groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }

    @PostConstruct
    internal fun avisarSemLista() {
        if (arquivos.keys.none { it.equals(empresa.trim(), ignoreCase = true) })
            LoggerFactory.getLogger(CatalogoCorrecoes::class.java).error(SEM_LISTA.format(empresa))
    }

    fun mantemStatus(contrato: Int): Boolean = excluidos.any { it.contrato == contrato && it.manterStatus }

    fun mantidoFora(contrato: Int): Boolean = excluidos.any { it.contrato == contrato && it.mantidoFora }

    fun buscar(id: String): CorrecaoPendencia? = itens.singleOrNull { it.id == id }

    /** Esta no arquivo, corrigido ou nao. Quem decide se as rotinas ainda pulam o contrato e [ContratosEmCorrecao]. */
    fun contemContrato(contrato: Int): Boolean = contrato in contratos

    /**
     * A nota (DocEntry da OINV) esta na lista? Lista ilegivel lanca erro em vez de responder false.
     * As notas de origem das devolucoes e as das apropriacoes listadas sao sempre a propria NOTA da correcao.
     */
    fun contemNota(docEntry: Int): Boolean = docEntry in notas
    fun contratosDaNota(docEntry: Int): Set<Int> = notas[docEntry].orEmpty()

    /** O mesmo para a devolucao (DocEntry da ORIN), inclusive a avulsa, sem documento base. */
    fun contemDevolucao(docEntry: Int): Boolean = docEntry in devolucoes
    fun contratosDaDevolucao(docEntry: Int): Set<Int> = devolucoes[docEntry].orEmpty()

    companion object {
        val ARQUIVOS = mapOf("SBOGRUPOROVEMA" to "correcao/pendencias-producao.json", "HOMOLOG" to "correcao/pendencias-homolog.json")

        private const val SEM_LISTA = "Correção de pendências: a empresa '%s' (sap.service.layer.companyDB) não tem lista; as rotinas de " +
            "apropriação e de devolução da venda futura ficam paradas até ela entrar em CatalogoCorrecoes.ARQUIVOS"
        internal val TIPOS_EXCLUIDOS = setOf("NOTA", "ORIN", "ODPI")

        fun carregar(arquivo: String, empresa: String): ListaCorrecoes {
            val lista = ClassPathResource(arquivo).inputStream.use { JacksonMappers.kotlin().readValue(it, ListaCorrecoes::class.java) }
            check(lista.empresa == empresa) { "A lista de correções $arquivo é da empresa ${lista.empresa}, não de $empresa" }
            check(lista.itens.map { it.id }.toSet().size == lista.itens.size) { "Correção repetida em $arquivo" }
            val porId = lista.itens.associateBy { it.id }
            lista.itens.forEach { item ->
                check(item.depoisDe.all { id -> porId[id]?.let { it.contrato == item.contrato && it.depoisDe.isEmpty() } == true }) {
                    "Correção ${item.id} depende de outra que não serve em $arquivo: ${item.depoisDe}"
                }
            }
            check(lista.excluidos.map { it.contrato }.toSet().size == lista.excluidos.size) { "Contrato excluído repetido em $arquivo" }
            lista.excluidos.filter { it.resolvidoPor != null }.forEach { e ->
                check(porId[e.resolvidoPor]?.contrato == e.contrato) { "A correção ${e.resolvidoPor} não é do contrato ${e.contrato} em $arquivo" }
            }
            val tipos = lista.excluidos.flatMap { it.documentos }.map { it.tipo }.toSet() - TIPOS_EXCLUIDOS
            check(tipos.isEmpty()) { "Tipo de documento desconhecido em $arquivo: $tipos" }
            return lista
        }
    }
}
