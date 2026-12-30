package br.andrew.sap.services.comercial

import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

/** Valor em mensagem para o usuario: R$ 1.234,56. Quem escreve a mensagem diz o sentido ("a devolver", "a pagar"), nao o sinal. */
internal fun BigDecimal.emReais(): String = formatar("#,##0.00")

/** Preco por unidade, que pode ter ate 4 casas: R$ 3,125. */
internal fun BigDecimal.emReaisPorUnidade(): String = formatar("#,##0.00##")

/** Saldo devedor (positivo) ou credor (negativo) de uma conta, por extenso em vez do sinal. */
internal fun BigDecimal.emReaisComNatureza(): String = when (signum()) {
    1 -> "${emReais()} a débito"
    -1 -> "${negate().emReais()} a crédito"
    else -> emReais()
}

private fun BigDecimal.formatar(numero: String): String =
    DecimalFormat("'R$ '$numero", DecimalFormatSymbols(Locale.of("pt", "BR"))).apply { roundingMode = RoundingMode.HALF_UP }.format(this)
