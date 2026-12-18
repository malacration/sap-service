package br.andrew.sap.model.authentication

import com.fasterxml.jackson.annotation.JsonIgnore

/**
 * Quem esta por tras de uma acao do portal, para o rastreio dos documentos e do historico do contrato.
 *
 * O [User] sozinho nao basta: o id dele e o SlpCode ou o EmployeeID, conforme o login, e o e-mail pode ser
 * o preferred_username (CPF) do Keycloak. Aqui cada dado fica no seu campo; o que nao se sabe fica nulo.
 */
data class IdentidadePortal(
    val nome: String,
    val usuario: String,
    /** OHEM.empID */
    val empId: Int? = null,
    /** OSLP.SlpCode */
    val slpCode: Int? = null,
    /** E-mail do colaborador no SAP (OHEM.email); sem ele, o do login quando e um e-mail de verdade. */
    val email: String? = null,
) {
    /** Codigo no SAP num campo so: E = colaborador, V = vendedor (ex.: E123/V45). */
    @get:JsonIgnore
    val codigoSap: String?
        get() = listOfNotNull(empId?.let { "E$it" }, slpCode?.let { "V$it" }).joinToString("/").ifEmpty { null }

    companion object {
        /** Desfaz o [codigoSap]: "E123/V45" -> (123, 45). */
        fun lerCodigoSap(codigo: String?): Pair<Int?, Int?> {
            val partes = codigo.orEmpty().split("/")
            fun parte(prefixo: String) = partes.firstOrNull { it.startsWith(prefixo) }?.drop(1)?.toIntOrNull()
            return parte("E") to parte("V")
        }

        /**
         * Nome para quando o cadastro nao diz: nunca o login (as vezes o CPF), so o codigo SAP, que ja e
         * mostrado no rastreio. Ex.: "Usuário do portal (E123/V45)".
         */
        fun nomeNeutro(empId: Int?, slpCode: Int?): String =
            IdentidadePortal("", "", empId, slpCode).codigoSap?.let { "Usuário do portal ($it)" } ?: "Usuário do portal"

        /** Parece documento (CPF/CNPJ) ou o proprio login: nao serve de nome para quem nao e admin. */
        fun nomeIdentifica(nome: String?, usuario: String?): Boolean {
            val n = nome?.trim().orEmpty()
            return n.isEmpty() || n == usuario?.trim() || DOCUMENTO.matches(n)
        }

        private val DOCUMENTO = Regex("[\\d.\\-/\\s]{8,}")

        private val EMAIL = Regex("[^\\s@]+@[^\\s@]+\\.[^\\s@]+")

        /** O token interno grava "null" em texto quando o usuario nao tem e-mail, e o Keycloak cai no CPF. */
        fun emailValido(valor: String?): String? = valor?.trim()?.takeIf { it.length <= 100 && EMAIL.matches(it) }

        /** So com o que o login traz, sem consultar o SAP. */
        fun doLogin(user: User): IdentidadePortal {
            val numero = user.id.toIntOrNull()?.takeIf { it > 0 }
            val email = emailValido(user.emailAddress)
            // no token interno o username vira o id: o e-mail do login diz mais
            val usuario = user.userName.trim().takeIf { it.isNotEmpty() && it != "null" && it != user.id } ?: email ?: user.id
            return IdentidadePortal(
                nome = user._name.trim().takeUnless { nomeIdentifica(it, usuario) }
                    ?: nomeNeutro(user.employeeId ?: numero.takeIf { user.origin == UserOriginEnum.EmployeesInfo },
                        user.salesPersonCode ?: numero.takeIf { user.origin == UserOriginEnum.SalePerson }),
                usuario = usuario,
                empId = user.employeeId ?: numero.takeIf { user.origin == UserOriginEnum.EmployeesInfo },
                slpCode = user.salesPersonCode ?: numero.takeIf { user.origin == UserOriginEnum.SalePerson },
                email = email,
            )
        }
    }
}
