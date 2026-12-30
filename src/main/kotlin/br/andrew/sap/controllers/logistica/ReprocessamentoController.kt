package br.andrew.sap.controllers.logistica
import JournalEntry
import br.andrew.sap.controllers.cadastro.BranchController
import br.andrew.sap.infrastructure.log.paraLog
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.calculadora.Receita
import br.andrew.sap.model.exceptions.SapGenericException
import br.andrew.sap.model.producao.Reprocessamento
import br.andrew.sap.services.abstracts.SapIndisponivelException
import br.andrew.sap.services.abstracts.nadaEnviado
import br.andrew.sap.services.comercial.ProductTreesService
import br.andrew.sap.services.comercial.operacao.OperacaoIncertaException
import br.andrew.sap.services.inventory.InventoryGenEntries
import br.andrew.sap.services.inventory.InventoryGenExits
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.stock.ItemsService
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.web.bind.annotation.*
import org.springframework.web.client.HttpClientErrorException
import java.math.BigDecimal


@RestController()
@RequestMapping("reprocessamento")
class ReprocessamentoController(
    val entradaEstoqueService: InventoryGenEntries,
    val saidaEstoqueService: InventoryGenExits,
    val journalEntriesService: JournalEntriesService,
    val itemService: ItemsService,
    val productTreesService: ProductTreesService,
    @Value("\${reprocessamento.account:1.1.3.003.00999}") val accountCode : String,
    @Value("\${reprocessamento.allow.prefix:PAC}") val prefixItemCode : String,

) {

    val logger = LoggerFactory.getLogger(BranchController::class.java)

    @GetMapping("entrada")
    fun getEntrada(): OData {
        return entradaEstoqueService.get()
    }

    @GetMapping("saida")
    fun getSaida(): OData {
        return saidaEstoqueService.get()
    }


    @GetMapping("entrada/{id}")
    fun getEntradaByid(@PathVariable id : String): OData {
        return entradaEstoqueService.getById(id)
    }

    @GetMapping("saida/{id}")
    fun getSaidaByid(@PathVariable id : String): OData {
        return saidaEstoqueService.getById(id)
    }

    @PostMapping()
    fun reprocessar(@RequestBody reprocessamento : Reprocessamento): Any? {
        if(!reprocessamento.itemCode.startsWith(prefixItemCode))
            throw Exception("Nao e permitido fazer reprocessamento de itens distintos de ${prefixItemCode}")
        val saida = try {
            saidaEstoqueService.save(reprocessamento.getSaida(accountCode))
        }catch (e : Exception){
            throw if(recusada(e)) e else if(nadaEnviado(e)) SapIndisponivelException(e) else saidaIncerta(reprocessamento, e)
        }
        val journalSaidaId = saida.get("TransNum")
        val entrada = try {
            val lc = journalEntriesService.getById(journalSaidaId?.toString() ?: "0").tryGetValue<JournalEntry>()
            val valorTotal = lc.journalEntryLines.sumOf { it.Credit }
            reprocessamento.itemCode
            val receita  = productTreesService.getById(reprocessamento.itemCode).tryGetValue<Receita>()
            val receitaLinha = receita.ProductTreeLines.find { it.ItemCode == reprocessamento.itemCodeTarget }
                ?: throw Exception("O ${reprocessamento.itemCodeTarget} nao existe na receita do ${reprocessamento.itemCodeTarget}")
            val qtdEntrada = receitaLinha.Quantity.divide(BigDecimal(receita.quantity)).multiply(BigDecimal(reprocessamento.quantidade))
            reprocessamento.getEntrada(accountCode,qtdEntrada, valorTotal, receitaLinha.Warehouse)
        }catch (e : Exception){
            //A entrada ainda nao foi enviada: devolver a saida e seguro.
            estornarSaida(reprocessamento, saida, e)
            throw e
        }
        try {
            return entradaEstoqueService.save(entrada)
        }catch (e : Exception){
            if(!recusada(e) && !nadaEnviado(e))
                throw entradaIncerta(reprocessamento, saida, e)
            estornarSaida(reprocessamento, saida, e)
            throw e
        }
    }

    /** [motivo] = a falha que levou ao estorno; continua como causa se o estorno tambem falhar. */
    private fun estornarSaida(reprocessamento: Reprocessamento, saida: OData, motivo: Exception) {
        var enviado = false
        try {
            val lc = journalEntriesService.getById(saida.get("TransNum")?.toString() ?: "0").tryGetValue<JournalEntry>()
            val estorno = reprocessamento.getReverseSaida(accountCode,lc.journalEntryLines.sumOf { it.Credit })
            enviado = true
            entradaEstoqueService.save(estorno)
        }catch (e : Exception){
            motivo.addSuppressed(e)
            throw estornoFalhou(reprocessamento, saida, motivo, incerto = enviado && !recusada(e) && !nadaEnviado(e))
        }
    }

    //So a resposta de recusa do SAP prova que a entrada nao foi gravada; queda, tempo esgotado e 5xx nao provam.
    private fun recusada(e: Exception) = e is SapGenericException || e is HttpClientErrorException

    private fun saidaIncerta(reprocessamento: Reprocessamento, e: Exception) = incerta(reprocessamento, e,
        "O SAP não confirmou a saída de estoque do produto ${reprocessamento.itemCode}, e a entrada não foi lançada. " +
        "${confira("saída", "Saida", reprocessamento)} Se existir, ela precisa ser estornada. Se não existir, nada foi gravado e a operação pode ser repetida.")

    //Estornar sem saber deixaria no estoque o produto novo e tambem o original.
    private fun entradaIncerta(reprocessamento: Reprocessamento, saida: OData, e: Exception) = incerta(reprocessamento, e,
        "A saída de estoque${numero(saida)} do reprocessamento ${reprocessamento.id} foi gravada, mas o SAP não confirmou a entrada do produto " +
        "${reprocessamento.itemCodeTarget}. ${confira("entrada", "Entrada", reprocessamento)} Se existir, está concluído. Se não existir, a saída " +
        "precisa ser estornada.")

    private fun estornoFalhou(reprocessamento: Reprocessamento, saida: OData, motivo: Exception, incerto: Boolean) = incerta(reprocessamento, motivo,
        "A saída de estoque${numero(saida)} do reprocessamento ${reprocessamento.id} foi gravada e a entrada do produto ${reprocessamento.itemCodeTarget} " +
        "não (${motivo.message}). " + if (incerto) "O SAP não confirmou o estorno da saída. ${confira("entrada", "Estorno", reprocessamento)} " +
            "Se não existir, a saída precisa ser estornada."
        else "O estorno da saída não foi gravado: não repita a operação e estorne no SAP a saída com a observação do diário " +
            "\"Saida Reprocessamento de Produtos ${reprocessamento.id}\".")

    private fun numero(saida: OData) = saida.get("DocNum")?.let { " Nº $it" } ?: ""

    private fun confira(documento: String, observacao: String, reprocessamento: Reprocessamento) =
        "Não repita a operação: confira no SAP se existe a $documento com a observação do diário " +
            "\"$observacao Reprocessamento de Produtos ${reprocessamento.id}\"."

    private fun incerta(reprocessamento: Reprocessamento, e: Exception, mensagem: String): OperacaoIncertaException {
        logger.error("Reprocessamento ${reprocessamento.id.paraLog()} precisa de conferencia no SAP: ${mensagem.paraLog(2000)}", e)
        return OperacaoIncertaException(mensagem, e)
    }
}
