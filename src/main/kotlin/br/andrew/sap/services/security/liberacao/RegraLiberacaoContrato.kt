package br.andrew.sap.services.security.liberacao

/**
 * Regras de liberacao por OTP amarradas a um contrato de venda futura.
 *
 * Diferente das travas da TransactionNotification (CUSTO, DEPOSITO, ...), estas nunca passam pelo
 * HANA: o codigo e validado so no backend, entra o DocEntry do contrato na formula do OTP e a troca
 * do codigo devolve um nonce de uso unico (ver LiberacaoContratoService).
 *
 * `papelPadrao` e o papel que gera o codigo quando o catalogo TRAVA_REGRA nao informa U_Papel.
 * O papel generico `liberacao_trava` nunca gera estas regras: cada uma tem quem libera.
 */
enum class RegraLiberacaoContrato(val papelPadrao: String, val descricao: String) {
    FRETE_TROCA("otp_frete_digitacao", "Frete digitado na troca de venda futura"),
    INADIMPLENCIA_CONTRATO("libera_inadimplencia_contrato", "Troca em contrato com adiantamento vencido"),
    DESCONTO_CONTRATO("libera_desconto_contrato", "Desconto acima do limite da comissao na troca");

    companion object {
        fun from(codigo: String?): RegraLiberacaoContrato? {
            val norm = codigo?.trim()?.uppercase() ?: return null
            return entries.firstOrNull { it.name == norm }
        }

        fun exigir(codigo: String?): RegraLiberacaoContrato =
            from(codigo) ?: throw IllegalArgumentException(
                "Regra de liberacao '${codigo ?: ""}' nao existe. Use: ${entries.joinToString { it.name }}")

        val papeis: Set<String> get() = entries.map { it.papelPadrao }.toSet()
    }
}
