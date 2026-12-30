package br.andrew.sap.model.sap.partner

import br.andrew.sap.model.cadastro.ContactOpaque
import br.andrew.sap.model.bank.PaymentMethod
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.annotation.JsonNaming
import java.util.Date


@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
class BusinessPartner() {
    constructor(cardName : String,
                type: BusinessPartnerType
    ) : this() {
        this.cardName = cardName
        this.cardType = type
    }

    fun setCpfCnpj(cpfCnpj: CpfCnpj, ierg: String? = null) {
        this.BPFiscalTaxIDCollection = listOf(BPFiscalTaxID(cpfCnpj,ierg))
    }

    @JsonIgnore
    fun getCpfCnpj() : CpfCnpj {
        return BPFiscalTaxIDCollection
            ?.filter { (it.TaxId0 != null && it.TaxId0!!.isNotBlank()) || (it.TaxId4 != null && it.TaxId4!!.isNotBlank()) }
            ?.map { CpfCnpj(it) }
            ?.first() ?: throw Exception("CpfCnpj not found")
    }

    var referencias: ReferenciaComercial? = null
    var freeText: String? = null
    var u_id_forca: String? = null
    var emailAddress: String? = null
    var phone1: String? = null
    var phone2: String? = null
    var cardName : String? = null
    var cardType : BusinessPartnerType? = null
    var cardCode : String? = null
    var salesPersonCode : Int? = null
    var salesEmployeeName : String? = null
    var TaxId0 : String? = null
    var TaxId4 : String? = null
    var U_fazer_fluxo_prazo : String? = "0"
    var attachmentEntry : Int? = null
    var CreateDate : String? = null
    var SlpCode : Int? = null

    var RemoveContacts : List<Int>? = null
//    var BPLID : String? = null
//    var DisabledForBP : String? = null
    var series : Int? = 77
    var ContactEmployees : MutableList<Person> = mutableListOf()
    var U_Rov_Data_Nascimento : String? = null
    var U_Rov_Nome_Mae : String? = null

    /** Chave do link publico de atualizacao cadastral: quem a tem altera o cadastro sem login. Lida do SAP, nunca escrita em JSON. */
    @field:JsonProperty("U_keyUpdate", access = JsonProperty.Access.WRITE_ONLY)
    @get:JsonProperty("U_keyUpdate", access = JsonProperty.Access.WRITE_ONLY)
    @set:JsonProperty("U_keyUpdate", access = JsonProperty.Access.WRITE_ONLY)
    var U_keyUpdate : String? = null
    var U_sysfeed_status : String? = null
    var U_dataSerasa : Date? = null
    /** Limite de credito para a tela. E o nome da coluna (OCRD.CreditLine) e das views; no Service Layer o campo e [CreditLimit]. */
    var CreditLine : Double? = null
    /** So lido do SAP. Nunca escrito em JSON: nao volta numa gravacao do cliente nem sai no link publico de cadastro. */
    @field:JsonProperty("CreditLimit", access = JsonProperty.Access.WRITE_ONLY)
    @get:JsonProperty("CreditLimit", access = JsonProperty.Access.WRITE_ONLY)
    @set:JsonProperty("CreditLimit", access = JsonProperty.Access.WRITE_ONLY)
    var CreditLimit : Double? = null
    var CurrentAccountBalance : Double? = null



    @JsonProperty("BPBranchAssignment")
    var bpBranchAssignment : List<BPBranchAssignment>? = null

    @JsonIgnoreProperties
    private var BPFiscalTaxIDCollection : List<BPFiscalTaxID>? = null
    @JsonIgnoreProperties
    private var BPPaymentMethods : List<PaymentMethod> = listOf()
    @JsonIgnoreProperties
    private var BPAddresses : List<Address> = listOf()

    @JsonProperty("BPPaymentMethods")
    fun getBPPaymentMethods(): List<PaymentMethod> {
        return BPPaymentMethods
    }

    @JsonProperty("BPPaymentMethods")
    fun setBPPaymentMethods(valor : List<PaymentMethod>) {
        BPPaymentMethods = valor
    }

    @JsonProperty("BPFiscalTaxIDCollection")
    fun getBPFiscalTaxIDCollection(): List<BPFiscalTaxID>? {
        return BPFiscalTaxIDCollection
    }
    @JsonProperty("BPFiscalTaxIDCollection")
    fun setBPFiscalTaxIDCollection(valor : List<BPFiscalTaxID>) {
        BPFiscalTaxIDCollection = valor
    }

    @JsonProperty("BPAddresses")
    fun getAddresses(): List<Address> {
        return BPAddresses
    }

    @JsonProperty("BPAddresses")
    fun setAddresses(valor : List<Address>) {
        BPAddresses = valor
    }

    //O SAP guarda entrega e cobranca como dois enderecos. Sem cobranca informada, ela e copia da
    //entrega (comportamento de sempre da integracao do forca de vendas)
    fun setAddresse(valor : Address, cobranca : Address? = null) {
        BPAddresses = listOf(
            valor.also { it.addressType = AddresType.bo_ShipTo },
            (cobranca ?: valor.duplicate()).also {
                it.addressName = null
                it.addressType = AddresType.bo_BillTo
            }
        )

    }

    override fun toString(): String {
        return "$cardCode - CNPJ($BPFiscalTaxIDCollection)"
    }

    fun clearDataNotAllowUpdated() {
        this.bpBranchAssignment = null
        BPFiscalTaxIDCollection = null
        BPPaymentMethods = listOf()
        this.RemoveContacts = null
        this.referencias = null
        this.U_keyUpdate = ""
    }

    @JsonIgnore
    fun getContactOpaque(): List<ContactOpaque> {
        return listOf(
            ContactOpaque(emailAddress?: "")
        )
    }
}
