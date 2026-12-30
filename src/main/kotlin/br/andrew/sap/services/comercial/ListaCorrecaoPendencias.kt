package br.andrew.sap.services.comercial

/**
 * Lista fixa de "Correcao de pendencias" da empresa conectada. O que esta nela e corrigido so por aquela tela: as
 * rotinas automaticas nao podem mexer nos mesmos documentos, senao a correcao entraria duas vezes (decisao do usuario
 * de 2026-12-22).
 *
 * O contrato sai da lista sozinho quando todas as correcoes dele terminam pela tela; o que espera decisao de uma pessoa, nunca.
 *
 * Falha ao ler a lista tem de lancar excecao: "nao sei" nunca pode virar "nao esta na lista".
 */
interface ListaCorrecaoPendencias {
    /** Contrato com alguma correcao na lista ou a espera de decisao de uma pessoa: as rotinas pulam o contrato inteiro. */
    fun contemContrato(contrato: Int): Boolean

    /** Nota de entrega (OINV) presente em alguma correcao da lista, ou a espera de decisao de uma pessoa. */
    fun contemNota(docEntry: Int): Boolean

    /** O mesmo para a devolucao (ORIN). */
    fun contemDevolucao(docEntry: Int): Boolean

    /** Para a tela: [contemContrato] pela ultima conferencia, sem esperar uma nova, que pode passar do prazo do proxy. */
    fun contemContratoSemEsperar(contrato: Int): Boolean

    /** O mesmo para a devolucao. */
    fun contemDevolucaoSemEsperar(docEntry: Int): Boolean
}
