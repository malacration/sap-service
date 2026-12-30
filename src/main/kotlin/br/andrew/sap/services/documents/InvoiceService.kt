package br.andrew.sap.services.documents

import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Parameter
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.sap.cadastro.BussinessPlace
import br.andrew.sap.model.sap.comercial.DocEntry
import br.andrew.sap.model.bank.Payment
import br.andrew.sap.model.bank.PaymentInvoice
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.model.sap.documents.base.Installment
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.sap.documents.DocumentStatus
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.exceptions.PixPaymentException
import br.andrew.sap.model.sap.cadastro.SalePerson
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.journal.OriginalJournal
import JournalEntry
import JournalEntryLines
import br.andrew.sap.model.sap.partner.BusinessPartner
import br.andrew.sap.model.dto.InstallmentPixConsulta
import br.andrew.sap.model.dto.InstallmentPixResumo
import br.andrew.sap.model.uzzipay.RequestPixDueDate
import br.andrew.sap.model.uzzipay.Transaction
import br.andrew.sap.model.uzzipay.builder.RequestPixDueDateSemContaBuilder
import br.andrew.sap.schedules.AutoApprovalPaymentCondition
import br.andrew.sap.services.rastreio.TipoCarimbo
import br.andrew.sap.services.security.AuthService
import br.andrew.sap.services.fiscal.BankPlusService
import br.andrew.sap.services.cadastro.BusinessPartnersService
import br.andrew.sap.services.cadastro.BussinessPlaceService
import br.andrew.sap.services.comercial.ConferenciaPixAdiantamento
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.abstracts.EntitiesService
import br.andrew.sap.services.abstracts.SqlQueriesService
import br.andrew.sap.services.bank.IncomingPaymentService
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.journal.EntryOriginalJournal
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.journal.ServiceOriginalJournal
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import br.andrew.sap.services.uzzipay.DynamicPixQrCodeService
import br.andrew.sap.services.uzzipay.PixPaymentVerificationService
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import org.springframework.web.client.RestTemplate
import br.andrew.sap.model.sap.documents.base.PixControleData
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit.MINUTES
import java.util.*

@Service
class InvoiceService(env: SapEnvrioment, restTemplate: RestTemplate, authService: AuthService,
                     val bussinessPlaceService: BussinessPlaceService,
                     val pixService : DynamicPixQrCodeService,
                     val bussinesPartnersService: BusinessPartnersService,
                     val incomingPaymentService: IncomingPaymentService,
                     val bankPlusService: BankPlusService,
                     val batchService: BatchService,
                     val journalEntriesService: JournalEntriesService,
                     val sqlQueriesService: SqlQueriesService
) :
        EntitiesService<Document>(env, restTemplate, authService), ServiceOriginalJournal {

    override val carimbo = TipoCarimbo.DOCUMENTO

    override fun path(): String {
        return "/b1s/v1/Invoices"
    }
    val logger: Logger = LoggerFactory.getLogger(AutoApprovalPaymentCondition::class.java)


    @Autowired
    lateinit var conferenciaPix: ConferenciaPixAdiantamento

    @Autowired
    lateinit var camposPix: br.andrew.sap.services.uzzipay.PixCamposSap

    fun createPix(docEntry : Int, parcelas : Int, jurosMoraPercent: Double = 0.0): List<Installment> {
        return createPix(docEntry,listOf(parcelas), jurosMoraPercent)
    }

    fun createPix(invoice: Invoice, parcelas: Int, jurosMoraPercent: Double = 0.0): List<Installment> =
        createPix(requireNotNull(invoice.docEntry), parcelas, jurosMoraPercent)

    fun createPix(invoice: Invoice, parcela: List<Int> = emptyList(), jurosMoraPercent: Double = 0.0): List<Installment> =
        createPix(requireNotNull(invoice.docEntry), parcela, jurosMoraPercent)

    @Autowired
    lateinit var travaPix: TravaContratoVendaFutura

    fun createPix(docEntry: Int, parcelas: List<Int> = emptyList(), jurosMoraPercent: Double = 0.0): List<Installment> =
        travaPix.executarPixNota(docEntry) { verificar ->
            val invoice = getById(docEntry).tryGetValue<Invoice>()
            check(invoice.DocumentStatus == DocumentStatus.bost_Open &&
                invoice.Cancelled != Cancelled.tYES) {
                "A nota está fechada ou cancelada. Atualize o documento."
            }
            gerarPix(invoice, parcelas, jurosMoraPercent, verificar)
        }

    @Autowired
    lateinit var odbc: OdbcClient

    private fun lerSaldoParcelas(nota: Invoice, ids: List<Int>) {
        val semPix = nota.documentInstallments.orEmpty().filter {
            it.InstallmentId != null && !it.isPixValido() && (ids.isEmpty() || it.InstallmentId in ids)
        }
        if (semPix.isEmpty()) return
        val saldos = odbc.consultar(SqlResource.carregar("odbc/fatura-saldo-parcelas.sql"),
            mapOf("nota" to nota.docEntry), 1000).rows
            .associate { it["Parcela"].toString().toBigDecimal().intValueExact() to it["Saldo"].toString().toBigDecimal() }
        semPix.forEach {
            it.valorEmAberto = checkNotNull(saldos[it.InstallmentId]) {
                "Não foi possível conferir o saldo da parcela ${it.InstallmentId}. Tente novamente."
            }
        }
    }

    private fun gerarPix(
        invoice: Invoice,
        parcela: List<Int>,
        jurosMoraPercent: Double,
        verificar: () -> Unit
    ): List<Installment> {
        lerSaldoParcelas(invoice, parcela)
        val partner = bussinesPartnersService.getById("'${invoice.CardCode}'").tryGetValue<BusinessPartner>()
        val builder = RequestPixDueDateSemContaBuilder(partner,invoice,parcela,jurosMoraPercent)
        val requestes = builder.build()
        val parcelasSolicitadas = builder.parcelasSolicitadas()
        if (requestes.isEmpty()) {
            return parcelasSolicitadas
        }
        camposPix.exigir()
        val ids = requestes.map { it.getInstallmentId() as Int }.toSet()
        val substituidas = parcelasSolicitadas.filter { it.InstallmentId in ids && !it.U_pix_reference.isNullOrBlank() }
        verificar()
        if (substituidas.isNotEmpty()) conferenciaPix.conferirSubstituicao(invoice, substituidas)
        PixInstallmentUpdater.gerarEGravar(invoice, requestes, {
            verificar()
            pixService.genereateFor(it)
        }, { docEntry, parcelas ->
            verificar()
            updatePixInstallments(docEntry, parcelas)
        })
        return parcelasSolicitadas
    }

    fun updatePixInstallments(docEntry: Int, installments: List<Installment>) {
        PixInstallmentUpdater.atualizar(
            this, sqlQueriesService, "installment-pix-persistido.sql",
            docEntry, installments, "da nota"
        )
    }

    fun getAllPixs(): List<InstallmentPixResumo> {
        return sqlQueriesService.getAll("installment-pix.sql")
    }

    fun getPixsParaConsultaFinal(agora: String, ultimoDoc: Int, ultimaParcela: Int): List<InstallmentPixConsulta> =
        sqlQueriesService.execute("installment-pix-consulta-final.sql",
            listOf(Parameter("now", agora), Parameter("doc", ultimoDoc), Parameter("parcela", ultimaParcela)))
            ?.tryGetValues<InstallmentPixConsulta>().orEmpty().take(5)

    fun getPixsGeradosParaConsulta(
        dataReferencia: OffsetDateTime
    ): List<InstallmentPixConsulta> {
        val agora = PixControleData.formatar(dataReferencia.truncatedTo(MINUTES))
        return sqlQueriesService.getAll(
            "installment-pix-consulta.sql",
            listOf(Parameter("now", agora))
        )
    }

    @Autowired
    lateinit var verificacaoPix: PixPaymentVerificationService

    fun baixaPixBy(docentry: DocEntry): List<Transaction> =
        travaPix.executarPixNota(requireNotNull(docentry.DocEntry)) { verificar ->
            val nota = getBy(docentry).tryGetValue<Invoice>()
            nota.documentInstallments.orEmpty().filter { !it.U_pix_reference.isNullOrBlank() }.mapNotNull {
                verificar()
                verificacaoPix.conferirManualmente(nota, it).takeIf { transacao -> transacao.paid }
            }
        }

    override fun getEntryOriginalJournal(jdtNum: Int): EntryOriginalJournal {
        val filter = Filter(
            Predicate("DocEntry", jdtNum, Condicao.EQUAL)
        )
        return get(filter).tryGetValues<Invoice>().first()
    }

    override fun getOriginalJournal(): OriginalJournal {
        return OriginalJournal.ttARInvoice
    }

    @Deprecated("Usar o metodo generico findById")
    fun findInvoiceById(id: Int, page : Pageable): Page<Invoice>? {
        val filter = Filter(
            Predicate("DocEntry", id,Condicao.EQUAL )
        )
        val result = get(filter,page)
        return result.tryGetPageValues<Invoice>(page)
    }
}
