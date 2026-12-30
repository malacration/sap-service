package br.andrew.sap.model.self.vendafutura

enum class Status {
    aberto,
    entregue,
    concluido,
    cancelado
}

/** Situacao como o usuario le; o nome do enum e o valor gravado no SAP. */
fun Status.descricao(): String = if (this == Status.concluido) "concluído" else name
