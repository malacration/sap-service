package br.andrew.sap.model.uzzipay

import br.andrew.sap.model.sap.documents.base.PixControleData
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.*

class RequestPixDueDate(
    val externalIdentifier: String,
    private val conta : ContaUzziPayPix,
    private val amount : BigDecimal,
    dueDate: LocalDate,
    val payer : Payer,
    private val cnpj: String,
    val keyType : Type = Type.EVP,
    val qrCodePurposeType : String = "BILLET",
) {
    private val dueDate: LocalDate = if (PixControleData.hoje().isAfter(dueDate)) {
        PixControleData.hoje().plusDays(1)
    } else {
        dueDate
    }

    constructor(externalIdentifier: String,
                conta: ContaUzziPayPix,
                amount: BigDecimal,
                dueDate: String, payer: Payer, cnpj: String,
                keyType: Type = Type.EVP) :
            this(externalIdentifier,conta,amount,
                LocalDate.parse(dueDate,DateTimeFormatter.ofPattern("yyy-MM-dd")),
                payer,
                cnpj,keyType)

    init { }
    val key = conta.chavePix

    @JsonIgnoreProperties
    fun getContaSelecioanda(contas : List<ContaUzziPayPix>): ContaUzziPayPix {
        return contas.first { it.cnpj == conta.cnpj }
    }

    @JsonIgnoreProperties
    fun getCnpj() : String {
        return cnpj
    }

    fun getAmount(): String {
        return "%.2f".format(Locale.ENGLISH, amount)
    }

    @JsonIgnoreProperties
    fun getInstallmentId(): Any {
        return externalIdentifier.split("-")[2].split(":")[1].toInt()
    }

    fun docEntry(): Int {
        return externalIdentifier.split("-")[1].replace("Entry","").toInt()
    }

    fun docType(): String {
        return externalIdentifier.split("-")[3]
    }

    fun docNum(): String {
        return externalIdentifier.split("-")[0].replace("Num","")
    }

    fun getDueDate(): String {
            if (PixControleData.hoje() == dueDate)
                return dueDate.plusDays(1).toString()
        return dueDate.toString();
    }
}


