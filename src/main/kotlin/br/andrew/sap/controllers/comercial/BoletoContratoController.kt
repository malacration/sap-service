package br.andrew.sap.controllers.comercial

import br.andrew.sap.services.comercial.BoletoBancoContratoService
import br.andrew.sap.services.fiscal.BankPlusService
import br.andrew.sap.services.fiscal.OrigemBoletoEnum
import br.andrew.sap.services.fiscal.lendoBoletoNoBanco
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** Segunda via do boleto de um adiantamento do contrato: quem ve o contrato imprime. So le; nunca emite nem cancela. */
@RestController
@RequestMapping("contrato-venda-futura")
class BoletoContratoController(
    private val leitura: LeituraContratoVendaFutura,
    private val boletosDoContrato: BoletoBancoContratoService,
    private val banco: BankPlusService,
) {
    @GetMapping("/{id}/adiantamentos/{docEntry}/parcelas/{parcela}/boleto")
    fun pdf(@PathVariable id: Int, @PathVariable docEntry: Int, @PathVariable parcela: Int, auth: Authentication): ResponseEntity<ByteArray> {
        leitura.exigir(id, auth)
        // do contrato, e com o adiantamento ainda valendo: o boleto do devolvido cobraria o que o cliente nao deve
        if (boletosDoContrato.listar(id).none { it.adiantamento == docEntry && it.parcela == parcela && !it.adiantamentoDesfeito }) throw semBoleto()
        val filial = leitura.responsavel(id).filial.toString()
        val boleto = lendoBoletoNoBanco { banco.getBoletosBy(filial, docEntry.toString(), OrigemBoletoEnum.adiantamento, comPrazo = true) }
            .filter { it.numeroDaParcela == parcela && it.id != null && it.statusDescricao?.trim()?.equals("Cancelado", true) != true }
            .maxByOrNull { it.id!! } ?: throw semBoleto()
        val pdf = lendoBoletoNoBanco { banco.getPdf(boleto.id.toString(), comPrazo = true) }?.takeIf { it.isNotEmpty() } ?: throw semBoleto()
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF).body(pdf)
    }

    private fun semBoleto() = AcessoContratoNegadoException("Não há boleto ativo para esta parcela.", HttpStatus.NOT_FOUND)
}
