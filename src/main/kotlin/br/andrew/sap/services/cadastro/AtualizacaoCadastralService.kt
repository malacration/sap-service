package br.andrew.sap.services.cadastro
import br.andrew.sap.model.sap.cadastro.SalePerson
import br.andrew.sap.model.sap.partner.BusinessPartner
import br.andrew.sap.model.telegram.TipoMensagem
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.thymeleaf.TemplateEngine
import org.thymeleaf.context.Context
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.*
import br.andrew.sap.services.integracao.MailService
import br.andrew.sap.services.integracao.TelegramRequestService
import br.andrew.sap.services.integracao.From
import br.andrew.sap.services.integracao.MyMailMessage
import br.andrew.sap.services.integracao.EmailAdrres


/**
 * [avisado] = ha e-mail ou Telegram ligado neste ambiente e o aviso ficou na fila; ele sai depois da resposta e a falha dele vai so
 * para o log.
 */
data class LinkAtualizacaoCadastral(val cardCode: String, val cardName: String?, val link: String, val avisado: Boolean)

@Service
class AtualizacaoCadastralService(
    val mailService: MailService,
    val templateEngine : TemplateEngine,
    val bpService: BusinessPartnersService,
    val salesPersonsService: SalesPersonsService,
    val telegramRequestService: TelegramRequestService,
    @Value("\${telegram.apiUrl:}") var apiUrl: String,
    @Value("\${atualizacao.url:http://localhost:4200/cadastro}")val urlAtualizacao : String
) {

    /** Link novo para o cliente; o anterior deixa de valer. */
    private fun novoLink(bp: BusinessPartner): String {
        val key = novaChave()
        bpService.atualizaKey(key,bp)
        return "$urlAtualizacao/$key"
    }

    fun atualizaCardCode(bp: BusinessPartner): String = avisar(bp, novoLink(bp))

    internal var emSegundoPlano: (Runnable) -> Unit = { Thread.ofVirtual().name("aviso-atualizacao-cadastral").start(it) }

    /**
     * O link anterior ja deixou de valer aqui: a resposta sai antes dos avisos, para o limite de tempo do proxy ou a falha deles nao
     * esconder o link novo de quem o pediu.
     */
    fun gerarPelaTela(bp: BusinessPartner): LinkAtualizacaoCadastral {
        val link = novoLink(bp)
        emSegundoPlano {
            try { avisar(bp, link) } catch (e: Exception) {
                logger.warn("Atualizacao cadastral de {}: link gerado, mas o aviso por e-mail ou Telegram falhou", bp.cardCode, e)
            }
        }
        return LinkAtualizacaoCadastral(bp.cardCode!!, bp.cardName, link, avisado = !mailService.disable || telegramRequestService.ligado())
    }

    /** E-mail para o vendedor e o comercial, e mensagem no grupo do Telegram. Devolve o texto do e-mail. */
    private fun avisar(bp: BusinessPartner, link: String): String {
        val body = templateEngine.process("atualizacao-cadastral",
            Context().also {
                it.setVariables(mapOf("name" to bp.cardName))
                it.setVariables(mapOf("link" to link))
            }
        )
        val data = SimpleDateFormat("dd/MM/yyy").format(Date())
        val titulo = "Atualização cadastral | ${bp.cardName} - ${data}"

        val vendedor = salesPersonsService.getById(bp.salesPersonCode!!).tryGetValue<SalePerson>()
        val to = mutableListOf<String>()
        vendedor.getEmailAddress().also {
            to.add(it)
        }
        From.COMERCIAL.getFrom()?.email?.also {
            to.add(it)
        }

        MyMailMessage(to.map { EmailAdrres(it) }, titulo, body)
            .also { mailService.sendEmail(it,true) }
        telegramRequestService.send("${titulo} - ${link}",TipoMensagem.geral)
        return body
    }

    companion object {
        private val logger = org.slf4j.LoggerFactory.getLogger(AtualizacaoCadastralService::class.java)
        private val sorteio = SecureRandom()
        private val FORMATO = Regex("[0-9a-f]{64}")

        /** Sorteada: a anterior vinha do codigo do cliente e da hora, que dava para adivinhar. */
        fun novaChave(): String = ByteArray(32).also { sorteio.nextBytes(it) }.joinToString("") { "%02x".format(it) }

        fun chaveValida(chave: String): Boolean = FORMATO.matches(chave)
    }
}