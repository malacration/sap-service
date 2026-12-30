package br.andrew.sap.services.comercial

import br.andrew.sap.model.sap.partner.AddresType
import br.andrew.sap.model.sap.partner.Address
import br.andrew.sap.model.sap.partner.BusinessPartner
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.services.cadastro.BusinessPartnersService
import com.fasterxml.jackson.annotation.JsonProperty
import org.springframework.stereotype.Service

/** Enderecos de entrega do cliente do contrato, para a tela de retirada. Falha na leitura sobe: lista vazia e cliente sem endereco. */
@Service
class EnderecosEntregaContratoService(private val clientes: BusinessPartnersService) {
    fun listar(contrato: Contrato): List<EnderecoEntregaDto> {
        val codigo = contrato.U_cardCode.replace("'", "''")
        val entregas = clientes.getById("'$codigo'").tryGetValue<BusinessPartner>().enderecosEntrega()
        val padrao = entregas.padrao(contrato.U_Localidade)
        return entregas.map { EnderecoEntregaDto(it.addressName, it.addressType?.name, it.Street, it.StreetNo, it.ZipCode, it.U_Localidade, it === padrao) }
    }
}

internal fun BusinessPartner.enderecosEntrega(): List<Address> = getAddresses().filter { it.addressType == AddresType.bo_ShipTo }

/** O da [localidade] do contrato, que e a usada no frete; senao o primeiro. A minuta e a retirada usam a mesma escolha. */
internal fun List<Address>.padrao(localidade: Int?): Address? =
    firstOrNull { localidade != null && it.U_Localidade == localidade } ?: firstOrNull()

/** Nomes do SAP: a tela monta com eles o mesmo BPAddress do cadastro. */
data class EnderecoEntregaDto(
    @get:JsonProperty("AddressName") val nome: String?,
    @get:JsonProperty("AddressType") val tipo: String?,
    @get:JsonProperty("Street") val rua: String?,
    @get:JsonProperty("StreetNo") val numero: String?,
    @get:JsonProperty("ZipCode") val cep: String?,
    @get:JsonProperty("U_Localidade") val localidade: Int?,
    val padrao: Boolean,
)
