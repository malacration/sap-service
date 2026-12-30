package br.andrew.sap.services.cadastro

import br.andrew.sap.model.sap.partner.Address
import br.andrew.sap.model.sap.partner.BusinessPartner
import br.andrew.sap.model.sap.partner.Person
import br.andrew.sap.model.sap.partner.ReferenciaComercial
import br.andrew.sap.model.sap.partner.Referencias

/**
 * O que a tela publica de atualizacao cadastral pode gravar. Ela devolve o cadastro inteiro que leu, entao campo fora do
 * formulario (limite, vendedor...) e ignorado, nao recusado. Campo novo no BusinessPartner so entra se for posto aqui.
 */
object FormularioCadastroPublico {
    private const val CONJUGE = "conjuge"

    /** [atual] e o cadastro no SAP do dono da chave; [enviado] veio de fora. Nulo em um campo = o SAP mantem o que tem. */
    fun cadastro(atual: BusinessPartner, enviado: BusinessPartner) = BusinessPartner().apply {
        // os valores padrao da classe iriam para o SAP
        series = null
        U_fazer_fluxo_prazo = null
        cardCode = atual.cardCode
        phone1 = enviado.phone1
        phone2 = enviado.phone2
        emailAddress = enviado.emailAddress
        U_Rov_Data_Nascimento = enviado.U_Rov_Data_Nascimento
        U_Rov_Nome_Mae = enviado.U_Rov_Nome_Mae
        setAddresses(enviado.getAddresses().map { endereco(atual, it) })
        ContactEmployees = enviado.ContactEmployees.mapNotNull { conjuge(atual, it) }.toMutableList()
    }

    /** Sobre o endereco do SAP: nome, tipo de logradouro e localidade (define o frete) nao mudam por aqui. */
    private fun endereco(atual: BusinessPartner, enviado: Address): Address {
        val existente = enviado.RowNum?.let { linha -> atual.getAddresses().firstOrNull { it.RowNum == linha } }
        return (existente?.duplicate()?.also { it.U_Localidade = existente.U_Localidade }
            ?: Address().also { it.addressName = enviado.addressName; it.RowNum = enviado.RowNum }).also {
            it.setBPCode(atual.cardCode)
            it.addressType = enviado.addressType ?: it.addressType
            it.Street = enviado.Street
            it.State = enviado.State
            it.County = enviado.County
            it.ZipCode = enviado.ZipCode
            it.Block = enviado.Block
            it.StreetNo = enviado.StreetNo
            it.BuildingFloorRoom = enviado.BuildingFloorRoom
        }
    }

    /** O formulario so edita o conjuge; os outros contatos voltam como foram lidos e ficam como estao no SAP. */
    private fun conjuge(atual: BusinessPartner, enviado: Person): Person? {
        val existente = enviado.InternalCode?.let { codigo -> atual.ContactEmployees.firstOrNull { it.InternalCode == codigo } ?: return null }
        if ((existente ?: enviado).U_tipoPessoa != CONJUGE) return null
        return Person().apply {
            InternalCode = existente?.InternalCode
            CardCode = atual.cardCode
            U_tipoPessoa = CONJUGE
            Name = enviado.Name
            DateOfBirth = enviado.DateOfBirth
            U_TX_IdFiscalAut = enviado.U_TX_IdFiscalAut
        }
    }

    fun referencias(atual: ReferenciaComercial, enviado: ReferenciaComercial) = ReferenciaComercial().apply {
        Code = atual.Code
        U_cardCode = atual.U_cardCode
        setReferencias(enviado.getReferencias().orEmpty().map { linha ->
            Referencias().apply {
                Code = atual.Code
                LineId = linha.LineId
                U_nome = linha.U_nome
                U_telefone = linha.U_telefone
            }
        })
    }
}
