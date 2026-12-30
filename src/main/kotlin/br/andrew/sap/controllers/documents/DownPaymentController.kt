package br.andrew.sap.controllers.documents

import br.andrew.sap.controllers.comercial.LeituraContratoVendaFutura
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.self.vendafutura.BoletoVf
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.services.documents.DownPaymentService
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.beans.factory.annotation.Value
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController


@RestController
@RequestMapping("down-payment")
class DownPaymentController(
    val service : DownPaymentService,
    @Value("\${pix.juros.mora.percent:0}") val jurosMoraPercent: Double
) {

    @GetMapping("")
    fun get(page : Pageable): Page<Document> {
        return service.get(page).tryGetPageValues(page)
    }

    @GetMapping("{id}")
    fun getById(@PathVariable id : Int): Any {
        return service.getById(id)
    }

    @GetMapping("contrato-venda-futura/{id}")
    fun getByContrato(@PathVariable id : Int, auth: Authentication): List<BoletoVf> =
        leituras.contrato("adiantamentos", id, autorizar = { leitura.exigir(id, auth) }) { lerDoContrato(id) }

    @org.springframework.beans.factory.annotation.Autowired
    lateinit var leitura: LeituraContratoVendaFutura

    @org.springframework.beans.factory.annotation.Autowired
    lateinit var leituras: br.andrew.sap.services.comercial.LeiturasContratoNoPrazo

    /** Sem o gateway de consultas a aba continua abrindo pelo Service Layer, so sem usado/disponivel. */
    private fun lerDoContrato(id: Int): List<BoletoVf> = try { classificacao.boletos(id) } catch (e: Exception) {
        org.slf4j.LoggerFactory.getLogger(javaClass).warn("Contrato {}: adiantamentos lidos pelo Service Layer, sem usado/disponivel", id, e)
        service.getByContratoVendaFuturaStatus(id)
    }

    @org.springframework.beans.factory.annotation.Autowired
    lateinit var classificacao: br.andrew.sap.services.comercial.AdiantamentoContratoService

    @org.springframework.beans.factory.annotation.Autowired
    lateinit var boletosBanco: br.andrew.sap.services.comercial.BoletoBancoContratoService

    // Aba "Boletos" do contrato. Parametro, nao caminho novo: o rules.yml (do swarm) ja libera esta rota
    // para quem ve a aba Adiantamentos, e "contrato-venda-futura/*" nao cobriria um segmento a mais.
    @GetMapping("contrato-venda-futura/{id}", params = ["banco"])
    fun getBoletosBanco(@PathVariable id : Int, auth: Authentication): List<br.andrew.sap.services.comercial.BoletoBanco> {
        leitura.exigir(id, auth)
        return boletosBanco.listar(id)
    }

    @PostMapping("contrato-venda-futura/{id}/pix")
    fun gerarPixByContrato(
        @PathVariable id : Int,
        @RequestParam("juros", defaultValue = "true") juros: Boolean = true,
        auth : Authentication
    ): List<BoletoVf> {
        if(auth !is User)
            throw Exception("Não foi possivel fazer a conversão de auth para User")
        if(!auth.isAllCreatePix(juros))
            throw Exception("Não é permitido criar pix!")
        leitura.exigir(id, auth)
        // sob a trava: a troca, a devolucao ou o encerramento do contrato pode estar devolvendo o mesmo adiantamento
        return travaContrato.executar(id) { service.createPixByContratoVendaFutura(id, if(juros) jurosMoraPercent else 0.0) }
    }

    @org.springframework.beans.factory.annotation.Autowired
    lateinit var travaContrato: br.andrew.sap.services.comercial.TravaContratoVendaFutura
}
