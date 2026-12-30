package br.andrew.sap.infrastructure.log

import br.andrew.sap.infrastructure.takeSemCortarSurrogate

/**
 * User text for a log line: one line, no control characters, at most [limite] characters. CodeQL (java/log-injection) follows the text
 * through the Regex and Char overloads of replace; keep the String ones.
 */
fun String?.paraLog(limite: Int = 200): String? = this
    ?.replace("\n", " ")?.replace("\r", " ")
    ?.filterNot { it.isISOControl() || it == '\u2028' || it == '\u2029' }
    ?.takeSemCortarSurrogate(limite)
