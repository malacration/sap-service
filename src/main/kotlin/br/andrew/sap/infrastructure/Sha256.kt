package br.andrew.sap.infrastructure

import java.security.MessageDigest

/** SHA-256 of the UTF-8 text in lowercase hex. Operation ids and history codes depend on this exact output. */
fun sha256Hex(texto: String): String =
    MessageDigest.getInstance("SHA-256").digest(texto.toByteArray()).joinToString("") { "%02x".format(it) }
