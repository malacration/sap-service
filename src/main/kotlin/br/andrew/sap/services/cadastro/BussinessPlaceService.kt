package br.andrew.sap.services.cadastro
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.authentication.UserOriginEnum
import br.andrew.sap.infrastructure.odata.Parameter
import br.andrew.sap.model.sap.cadastro.BussinessPlace
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.model.sap.cadastro.Branch
import br.andrew.sap.services.abstracts.EntitiesService
import br.andrew.sap.services.abstracts.SqlQueriesService
import org.springframework.cache.annotation.Cacheable
import org.springframework.stereotype.Service
import org.springframework.web.client.RestTemplate
import br.andrew.sap.services.security.AuthService

@Service
class BussinessPlaceService(
    val sqlQuerysServices : SqlQueriesService,
    env: SapEnvrioment, restTemplate: RestTemplate, authService: AuthService) :
        EntitiesService<BussinessPlace>(env, restTemplate, authService) {

    override fun path(): String {
        return "/b1s/v1/BusinessPlaces"
    }

    open fun getAllBusinessPlaces(): List<BussinessPlace> {
        return getAll(BussinessPlace::class.java)
    }

    // Cache curto: o login via Keycloak chama a cada requisicao, e uma filial
    // liberada no SAP precisa aparecer em poucos minutos.
    @Cacheable("filiais-vendedor")
    fun getFilialBySalesPerson(idVendedor : Int): List<Branch> {
        return sqlQuerysServices.execute("filiais-vendedor.sql",Parameter("vendedor",idVendedor))!!.tryGetValues<Branch>()
    }

    @Cacheable("filiais-colaborador")
    fun getFilialByEmployee(idColaborador : Int): List<Branch> {
        return sqlQuerysServices.execute("filiais-colaborador.sql",Parameter("colaborador",idColaborador))!!.tryGetValues<Branch>()
    }
}

/**
 * Filiais que o usuario pode escolher: admin e vendedor_admin, todas; os demais, as do cadastro de vendedor ou de colaborador no SAP.
 * O login interno guarda no token as do momento em que entrou, e elas valem enquanto ele for usado (ele nao expira). Fora da classe para as consultas do
 * cadastro passarem pelo cache.
 */
fun BussinessPlaceService.filiaisDoUsuario(usuario: User): List<Branch> {
    if(usuario.superVendedor() > -1)
        return getAll(Branch::class.java)
    val doCadastro = when {
        // pode ser vendedor: herdaria as filiais de colaborador
        usuario.vinculoVendedorFalhou -> listOf()
        usuario.origin == UserOriginEnum.SalePerson -> getFilialBySalesPerson(usuario.getIdInt())
        usuario.origin == UserOriginEnum.EmployeesInfo -> getFilialByEmployee(usuario.getIdInt())
        else -> listOf()
    }
    val soDoLogin = usuario.bussinesPlace - doCadastro.map { it.BPLId }.toSet()
    return if(soDoLogin.isEmpty()) doCadastro
    else doCadastro + getAll(Branch::class.java).filter { it.BPLId in soDoLogin }
}
