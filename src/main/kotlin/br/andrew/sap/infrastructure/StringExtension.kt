package br.andrew.sap.infrastructure

/**
 * Corta em no maximo [limite] unidades UTF-16 sem deixar um surrogate pela metade: se o corte cair
 * entre as duas metades de um emoji (ou outro caractere fora do BMP), descarta a metade alta.
 */
fun String.takeSemCortarSurrogate(limite: Int): String {
    val cortada = take(maxOf(limite, 0))
    return if (cortada.length < length && cortada.lastOrNull()?.isHighSurrogate() == true) cortada.dropLast(1) else cortada
}
