package br.andrew.sap.model.dto

//vinculo do usuario logado com um vendedor (SalesPersons) - so preenchido quando
//User.origin == UserOriginEnum.SalePerson (ver IndexController.me())
data class VendedorVinculadoDto(
    val salesEmployeeCode: Int,
    val salesEmployeeName: String
)

data class MeuUsuarioDto(
    val id: String,
    val userName: String,
    val emailAddress: String?,
    val origin: String,
    val bussinesPlace: List<Int>,
    val roles: List<String>,
    val vendedor: VendedorVinculadoDto?,
    /** User.salesPersonCode: so o login SSO preenche; no login antigo de vendedor o codigo e o proprio [id]. */
    val salesPersonCode: Int? = null,
    /** User.avisoFilial: o que falta no cadastro quando o login esta sem filial. */
    val avisoFilial: String? = null
)
