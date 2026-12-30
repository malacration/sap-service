package br.andrew.sap.model.authentication

import com.fasterxml.jackson.annotation.JsonIgnore
import org.springframework.security.core.Authentication
import org.springframework.security.core.GrantedAuthority
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.userdetails.UserDetails

class User(val id : String,
           val _name : String,
           val origin : UserOriginEnum,
           val userName : String,
           val emailAddress : String? = null,
           val _password : String? = null,
           var bussinesPlace : List<Int>,
           var roles : List<String> = listOf()) : UserDetails, Authentication {

    private var authenticated = true
    var otp : Int? = null

    /**
     * Colaborador (OHEM.empID) e vendedor (OSLP.SlpCode) por tras do login SSO. O [id] guarda so um deles:
     * quem tem vendedor vinculado opera com o SlpCode e o colaborador se perdia. Usados no rastreio.
     */
    @get:JsonIgnore
    var employeeId : Int? = null
    @get:JsonIgnore
    var salesPersonCode : Int? = null

    /** Filiais do cadastro de colaborador, quando [bussinesPlace] nao sao elas (login vinculado a vendedor). So para [filiaisDeLeitura]. */
    @get:JsonIgnore
    var filiaisColaborador : List<Int>? = null

    /** O login nao conseguiu consultar o vendedor vinculado: o [id] e o do colaborador, mas pode haver um vendedor. */
    @get:JsonIgnore
    var vinculoVendedorFalhou = false

    /** O login nao conseguiu consultar as filiais no SAP: [bussinesPlace] vazio nao quer dizer que falta cadastro. */
    @get:JsonIgnore
    var filiaisNaoConsultadas = false

    fun getIdInt() : Int{
        return id.toIntOrNull() ?: throw Exception("O ID do seu login contem algum erro ${id}")
    }
    override fun getName(): String? {
        return _name
    }

    override fun getAuthorities(): List<out GrantedAuthority> {
        return roles.map { SimpleGrantedAuthority(it) }
    }

    override fun getCredentials(): Any {
        return this
    }

    override fun getDetails(): Any {
        return this
    }

    override fun getPrincipal(): Any {
        return id
    }

    override fun isAuthenticated(): Boolean {
        return authenticated
    }

    override fun setAuthenticated(isAuthenticated: Boolean) {
        authenticated = isAuthenticated
    }

    fun isAdmin(): Boolean {
        return roles.contains("admin")
    }

    fun superVendedor(): Int {
        return if(roles.contains("vendedor_admin") || isAdmin())
            Int.MAX_VALUE
        else
            -1
    }

    /** O id so e codigo de vendedor quando a origem e SalePerson; senao e o codigo do colaborador, que pode coincidir. */
    fun codigoVendedor(): Int? = salesPersonCode ?: id.toIntOrNull()?.takeIf { origin == UserOriginEnum.SalePerson }

    /** Filiais em que ve todos os documentos de venda, e nao so os da carteira. O vendedor_viewer usa as do cadastro de colaborador. */
    fun filiaisDeLeitura(): Set<Int> {
        val doPapel = if (roles.any { it in LEEM_PELA_FILIAL_DO_LOGIN }) bussinesPlace else emptyList()
        val deConsulta = if (VIEWER !in roles) emptyList()
            else filiaisColaborador ?: bussinesPlace.takeIf { origin == UserOriginEnum.EmployeesInfo }.orEmpty()
        return (doPapel + deConsulta).toSet()
    }

    /** O que falta quando o login esta sem filial, para a tela dizer; nulo quando tem filial ou nao precisa (admin). */
    fun avisoFilial(): String? = when {
        isAdmin() || origin == UserOriginEnum.Integracao || bussinesPlace.isNotEmpty() -> null
        filiaisNaoConsultadas -> "Não foi possível consultar no SAP as filiais do seu login. Tente novamente em alguns minutos."
        origin == UserOriginEnum.SalePerson -> "Seu login está sem filial: falta a filial no cadastro do vendedor vinculado a ele no SAP. " +
            "Peça ao administrador para incluir."
        else -> "Seu login está sem filial: falta a filial no seu cadastro de colaborador no SAP. Peça ao administrador para incluir."
    }

    /** [recusa] por filial, com o [avisoFilial] quando a causa e o login estar sem nenhuma. */
    fun recusaPorFilial(recusa: String): String = listOfNotNull(recusa, avisoFilial()).joinToString(" ")

    /** Lista os contratos das proprias filiais, e nao so os da carteira. */
    fun listaContratosDaFilial(): Boolean = !isAdmin() && roles.any { it in LISTAM_PELA_FILIAL }

    /**
     * Vendedor do recorte "so os meus" (contratos e clientes). Sem vendedor vinculado, vendedor e papeis da venda futura nao
     * casam com vendedor nenhum; os demais (ex.: cobranca) seguem com o [id], ate o negocio decidir o que devem ver.
     */
    fun vendedorDoRecorte(): String = codigoVendedor()?.toString()
        ?: if (vinculoVendedorFalhou || roles.any { it == "vendedor" || it in LISTAM_PELA_FILIAL }) NENHUM_VENDEDOR else id

    /** O [vendedorDoRecorte] para as consultas que filtram por numero. */
    fun codigoDoRecorte(): Int = vendedorDoRecorte().toIntOrNull() ?: throw Exception("O ID do seu login contem algum erro ${id}")

    fun isAllCreatePix(juros : Boolean) : Boolean{
        return if((roles.contains("pix") && juros) || roles.contains("pix_admin"))
            true
        else
            false
    }

    fun isListAllBusinessPartner(): Boolean {
        return isAdmin() || roles.contains("vendedor_admin") || roles.contains("caixa")
    }

    @JsonIgnore
    override fun getPassword(): String? {
        return _password
    }

    override fun getUsername(): String {
        return id
    }

    override fun isAccountNonExpired(): Boolean {
        TODO("Not yet implemented")
    }

    override fun isAccountNonLocked(): Boolean {
        TODO("Not yet implemented")
    }

    override fun isCredentialsNonExpired(): Boolean {
        TODO("Not yet implemented")
    }

    override fun isEnabled(): Boolean {
        return true
    }

    companion object {
        /** So consulta: ve os documentos de venda da filial e imprime a cobranca deles, sem nenhuma acao. */
        const val VIEWER = "vendedor_viewer"
        private val LEEM_PELA_FILIAL_DO_LOGIN = setOf("vendedor_admin", "vf_adiantamento", "vf_devolucao_entrega")
        private val LISTAM_PELA_FILIAL = LEEM_PELA_FILIAL_DO_LOGIN + VIEWER
        /** Nao e codigo de ninguem (o -1 e o "nenhum vendedor" do SAP, que tem clientes). */
        private const val NENHUM_VENDEDOR = "-2"
    }
}