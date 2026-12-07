package br.andrew.sap.model.sap.documents

import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.base.DocumentLines
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming

@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
class OrderSales(CardCode: String,
                 @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "YYY-MM-dd", timezone = "UTC")
                 DocDueDate: String?,
                 DocumentLines: List<DocumentLines>,
                 BPL_IDAssignedToInvoice: String = "")
    : Document(CardCode, DocDueDate, DocumentLines, BPL_IDAssignedToInvoice) {

    var header : String? = null
    var DocEntry : String? = null
    var ItemCode : String? = null
    var Dscription : String? = null
    var BuyUnitMsr : String? = null
    var U_LocalidadeS : Number? = null
    var Name : String? = null
    var OnHand : String? = null
    var Quantity : Number? = null
    var Weight1 : Number? = null
    var IsCommited : Number? = null
    var UnitPrice : Number? = null
    var WarehouseCode : String? = null
    var Usage : Number? = null
    //Nome da utilizacao (OUSG.Usage) da linha, para a lista da ordem de carregamento.
    var UsageName : String? = null
    var TaxCode : String? = null
    var CostingCode : String? = null
    var CostingCode2 : String? = null
    var BaseLine : Number? = null
    //13 = linha de fatura de reserva (busca/ordem de carregamento); pedido vem sem.
    var BaseType : Number? = null
    //So fatura de reserva: teto da retirada nesta ordem (OpenQty menos outras ordens Abertas).
    var SaldoFatura : Number? = null
    //NF de venda futura: frete por unidade sem arredondar, para a tela recalcular o frete ao mudar a retirada.
    var FreteUnitario : Double? = null
    //O que resta do frete da NF (frete - DrawnTotal): teto do frete da retirada, como na entrega.
    var FreteRestante : Double? = null
    //Cidade do endereco de entrega (busca do carregamento): filtro de cidade e localidade de NF antiga.
    var CityS : String? = null
    var UomCode : String? = null
    var PrecoNegociado : Double? = null
    var PrecoBase : Double? = null
    var Comentario: String? = null
    var FretePorLinha: Double? = null
    var SlpName: String? = null
    var DistribSum: Double? = null
    var Telephone: String? = null
    var Mobil: String? = null
    //Contato do cliente (cadastro do parceiro, OCRD): celular e, se nao houver, o telefone. So as views da ordem
    //de carregamento preenchem; a pessoa de contato do pedido (OCPR) nao tem telefone no HOMOLOG2.
    var ClienteCelular: String? = null
    var ClienteTelefone: String? = null

    override fun toString(): String {
        return "OrderSales(CardCode='$CardCode', Branch='${getBPL_IDAssignedToInvoice()}', docEntry=$docEntry, docNum=$docNum, pedido_forca=$u_id_pedido_forca)"
    }


    fun duplicate() : OrderSales {
        val produtos = DocumentLines.map { it.Duplicate() }
        return OrderSales(CardCode,DocDueDate,produtos, getBPL_IDAssignedToInvoice()).also {
            it.model = model
            it.documentInstallments = this.documentInstallments
            it.journalMemo = this.journalMemo
            it.docDate = this.docDate
            it.controlAccount = this.controlAccount
        }
    }

    fun toDocument(type : DocumentTypes, sequenceCode : Int): OrderSales {
        this.DocEntry = null
        this.docNum = null
        this.SequenceCode = sequenceCode
        this.TransNum = null
        this.Cancelled = null
        this.DocumentLines.map { it.toInvoice(this.docObjectCode ?: throw Exception("O docType nao pode ser null")) }
        this.docObjectCode = type
        return this
    }
}
//data de entrega - ORDRdocduedate
