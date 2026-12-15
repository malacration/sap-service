package br.andrew.sap.controllers.logistica

import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Order
import br.andrew.sap.infrastructure.odata.OrderBy
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.producao.AtualizacaoOrdemProducao
import br.andrew.sap.model.producao.OrdemProducao
import br.andrew.sap.model.producao.OrdemProducaoInvalidaException
import br.andrew.sap.model.producao.OrdemProducaoDetalhe
import br.andrew.sap.model.producao.ProdutoDaOrdem
import br.andrew.sap.model.producao.StatusOrdemProducao
import br.andrew.sap.services.logistica.ProductionOrdersService
import br.andrew.sap.services.stock.ItemsService
import br.andrew.sap.services.comercial.ProductTreesService
import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.format.annotation.DateTimeFormat
import java.time.LocalDate
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.client.HttpClientErrorException

@RestController
@RequestMapping("ordens-producao")
class OrdemProducaoController(
    val service: ProductionOrdersService,
    val itemsService: ItemsService,
    val productTreesService: ProductTreesService,
) {

    private val logger = LoggerFactory.getLogger(OrdemProducaoController::class.java)

    /**
     * Ordens de producao da mais nova para a mais antiga. `status` aceita varios valores
     * (PLANEJADA, LIBERADA, FECHADA, CANCELADA ou o nome do SAP); vazio traz todos. `tipo` e o prefixo
     * do produto (INS, PDC, PAC) e `de`/`ate` o periodo de lancamento; ausentes nao filtram.
     */
    @GetMapping("")
    fun listar(
        @RequestParam(required = false) status: List<String>?,
        @RequestParam(required = false) tipo: List<String>?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) de: LocalDate?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) ate: LocalDate?,
        page: Pageable,
    ): Page<OrdemProducao> {
        return service.get(filtro(status, tipo, de, ate), OrderBy("AbsoluteEntry", Order.DESC), page)
            .tryGetPageValues(page)
    }

    /**
     * Ordem com as linhas. Nem toda versao do Service Layer devolve ItemName na linha, entao o nome
     * que faltar e buscado no cadastro de itens numa consulta so.
     */
    @GetMapping("{id}")
    fun detalhe(@PathVariable id: Int): OrdemProducaoDetalhe {
        val ordem = service.getById(id).tryGetValue<OrdemProducaoDetalhe>()
            .let { it.copy(Produto = it.ItemNo?.let(::produto)) }
        val semNome = ordem.ProductionOrderLines
            .filter { it.ItemName.isNullOrBlank() && it.ItemType != "pit_Text" }
            .mapNotNull { it.ItemNo }
            .distinct()
        if (semNome.isEmpty())
            return ordem
        val nomes = nomesDosItens(semNome)
        return ordem.copy(ProductionOrderLines = ordem.ProductionOrderLines.map {
            if (it.ItemName.isNullOrBlank()) it.copy(ItemName = nomes[it.ItemNo]) else it
        })
    }

    /**
     * Lote e validade digitados na tela de detalhe (autosave por campo). So U_lote_producao e
     * U_validade_producao passam (ver AtualizacaoOrdemProducao); chave ausente fica como esta.
     * O status da ordem nao e checado aqui: se o SAP recusar (ordem fechada/cancelada, por exemplo),
     * a mensagem dele volta para a tela. Devolve o cabecalho relido do SAP, com os valores gravados.
     */
    @PatchMapping("{id}")
    fun atualizar(@PathVariable id: Int, @RequestBody(required = false) corpo: Map<String, Any?>?): OrdemProducao {
        val atualizacao = AtualizacaoOrdemProducao.de(corpo)
        try {
            service.update(atualizacao.paraSap(), id.toString())
        } catch (e: HttpClientErrorException) {
            throw OrdemProducaoRecusadaException(e)
        }
        return service.getById(id).tryGetValue<OrdemProducao>()
    }

    @ExceptionHandler(OrdemProducaoInvalidaException::class)
    fun onInvalida(e: OrdemProducaoInvalidaException) = ResponseEntity
        .status(HttpStatus.BAD_REQUEST)
        .body(mapOf("erro" to "ordem_producao_invalida", "mensagem" to e.message))

    // JSON quebrado no corpo do PATCH: 400 com mensagem, nao 500.
    @ExceptionHandler(HttpMessageNotReadableException::class)
    fun onIlegivel(e: HttpMessageNotReadableException) =
        onInvalida(OrdemProducaoInvalidaException("Corpo da requisição inválido ou ilegível."))

    @ExceptionHandler(OrdemProducaoRecusadaException::class)
    fun onRecusada(e: OrdemProducaoRecusadaException): ResponseEntity<Map<String, String?>> {
        logger.warn("SAP recusou a atualizacao da ordem de producao: {}", e.message)
        val status = if (e.status == HttpStatus.NOT_FOUND) HttpStatus.NOT_FOUND else HttpStatus.UNPROCESSABLE_ENTITY
        return ResponseEntity.status(status).body(mapOf("erro" to "sap_recusou", "mensagem" to e.message))
    }

    /**
     * Erro 4xx do Service Layer no PATCH, com a mensagem do SAP (ex.: documento fechado). O corpo e lido
     * direto (e nao por getResponseBodyAs, que depende do conversor do RestTemplate): o v1 manda
     * error.message.value e o v2 manda error.message como texto.
     */
    class OrdemProducaoRecusadaException(val causa: HttpClientErrorException) : RuntimeException(
        mensagemDoSap(causa)?.let { "SAP: $it" }
            ?: "SAP recusou a alteração da ordem de produção (${causa.statusCode.value()}).",
        causa,
    ) {
        val status: HttpStatus? = HttpStatus.resolve(causa.statusCode.value())

        companion object {
            private val mapper = ObjectMapper()

            fun mensagemDoSap(e: HttpClientErrorException): String? = runCatching {
                val mensagem = mapper.readTree(e.responseBodyAsString).path("error").path("message")
                (if (mensagem.isTextual) mensagem.asText() else mensagem.path("value").asText(null))
            }.getOrNull()?.takeIf { it.isNotBlank() }
        }
    }

    /**
     * Validade (U_ValidadeProduto, em dias), peso e unidade de venda (SWeight1/SalUnitMsr) e a formula
     * do SysFeed (U_LbrOne_Id da estrutura). Complemento do formulario: se o cadastro falhar, a ordem
     * sai sem ele e o operador preenche a mao.
     */
    fun produto(itemCode: String): ProdutoDaOrdem? {
        val item = runCatching { itemsService.getById(itemCode) }
            .onFailure { logger.warn("Cadastro do item {} indisponivel para a ordem de producao", itemCode, it) }
            .getOrNull() ?: return null
        val formula = runCatching { productTreesService.getById(itemCode)["U_LbrOne_Id"] }.getOrNull()
        return ProdutoDaOrdem(
            ValidadeDias = (item["U_ValidadeProduto"] as? Number)?.toInt(),
            PesoSaco = (item["SalesUnitWeight"] as? Number)?.toDouble()?.takeIf { it > 0 },
            UnidadeVenda = item["SalesUnit"]?.toString(),
            Formula = (formula as? Number)?.toInt(),
        )
    }

    private fun nomesDosItens(codigos: List<String>): Map<String, String?> {
        return itemsService.get(Filter(Predicate("ItemCode", codigos, Condicao.IN)), Pageable.ofSize(codigos.size))
            .tryGetValues<Map<String, Any?>>()
            .associate { it["ItemCode"].toString() to it["ItemName"]?.toString() }
    }

    fun filtro(status: List<String>?, tipo: List<String>? = null, de: LocalDate? = null, ate: LocalDate? = null): Filter {
        val filtro = Filter()
        val valores = status.orEmpty().filter { it.isNotBlank() }
            .map { StatusOrdemProducao.from(it.trim()).sap }
            .distinct()
        if (valores.isNotEmpty())
            filtro.add(Predicate("ProductionOrderStatus", valores, Condicao.IN))
        // Tipo vai direto pro $filter: so passa prefixo conhecido.
        val prefixos = tipo.orEmpty().filter { it.isNotBlank() }.map { it.trim().uppercase() }.distinct()
        prefixos.forEach { require(it in TIPOS_PRODUTO) { "Tipo de produto inválido: $it" } }
        if (prefixos.isNotEmpty())
            filtro.add(Predicate("ItemNo", prefixos, Condicao.STARTS_WITH))
        de?.let { filtro.add(Predicate("PostingDate", it.toString(), Condicao.GREAT_EQUAL)) }
        ate?.let { filtro.add(Predicate("PostingDate", it.toString(), Condicao.LESS_EQUAL)) }
        return filtro
    }

    companion object {
        val TIPOS_PRODUTO = setOf("INS", "PDC", "PAC")
    }
}
