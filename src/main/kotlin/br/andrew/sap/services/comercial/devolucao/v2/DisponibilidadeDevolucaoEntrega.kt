package br.andrew.sap.services.comercial.devolucao.v2

import br.andrew.sap.infrastructure.sha256Hex
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.services.comercial.correcao.Leitura
import br.andrew.sap.services.comercial.devolucao.DevolvidoDaNota
import br.andrew.sap.services.comercial.devolucao.DevolvidoPorNotaService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode

/** Read-only snapshot. Any provenance not established by the queries is explicitly blocked. */
@Service
class DisponibilidadeDevolucaoEntrega(
    private val invoices: InvoiceService,
    private val odbc: OdbcClient,
    private val devolvidoPorNota: DevolvidoPorNotaService,
) {
    private companion object { const val LIMITE = 10000 }

    fun casasQuantidade(nota: Int): Int {
        val rows = odbc.consultar(SqlResource.carregar("odbc/devolucao-v2-valores.sql"), mapOf("nota" to nota), 2).rows
        require(rows.size == 1) { "Não foi possível determinar a precisão de quantidade do SAP" }
        return rows.single().int("QtyDec").also { require(it in 0..10) { "Precisão de quantidade inválida" } }
    }

    fun consultar(contrato: Int, nota: Int, usuario: User): ItensDevolucao {
        val invoice = invoices.getById(nota).tryGetValue<Invoice>()
        require(invoice.U_venda_futura == contrato) { "A nota não pertence ao contrato informado" }
        val filial = invoice.getBPL_IDAssignedToInvoice()
        require("admin" in usuario.roles || filial.toIntOrNull() in usuario.bussinesPlace) { usuario.recusaPorFilial("Você não tem acesso à filial da nota.") }
        val bloqueios = mutableListOf<Bloqueio>()
        if (invoice.U_entrega_vf != 1) bloqueios += Bloqueio("NAO_ENTREGA_VF", "A nota não é uma entrega de venda futura.")
        if (invoice.Cancelled == Cancelled.tYES) bloqueios += Bloqueio("NOTA_CANCELADA", "A nota está cancelada.")
        val params = mapOf("nota" to nota)
        fun consulta(nome: String) = odbc.consultar(SqlResource.carregar("odbc/$nome.sql"), params, LIMITE).let {
            check(!it.truncated && it.rows.size < LIMITE) { "Consulta $nome truncada" }
            it.rows
        }
        val devolvidoNoContrato = Leitura { devolvidoPorNota.consultar(contrato)[nota] }
        val linhas = consulta("devolucao-v2-linhas")
        val movimentos = consulta("devolucao-v2-lotes-nota")
        val retornos = consulta("devolucao-v2-retornos")
        val identidades = consulta("devolucao-v2-identidade-lotes")
            .associate { (it.string("ItemCode") to it.string("BatchNum")) to it.int("Identidades") }
        bloqueios += devolucoesIndiretas { consulta("devolucao-v2-devolucoes-indiretas") }
        require(linhas.isNotEmpty()) { "Não foi possível obter as linhas da nota" }
        val numeros = linhas.map { it.int("LineNum") }.toSet()
        val numerosNota = invoice.DocumentLines.mapNotNull { it.LineNum }.toSet()
        if (numerosNota != numeros)
            bloqueios += Bloqueio("LINHAS_INCOMPLETAS", "Não foi possível conferir todas as linhas da nota.")
        if (numeros.size != linhas.size || retornos.any { it.int("BaseLine") !in numeros })
            bloqueios += Bloqueio("LINHAS_DIVERGENTES", "As linhas da nota ou das devoluções estão inconsistentes.")
        val depositoDevolucao = ParametrosFiscaisDevolucaoSap.DEPOSITO_DEVOLUCAO[filial.toIntOrNull()]
        val copiadas = linhas.map { row ->
            val numero = row.int("LineNum")
            val item = row.string("ItemCode")
            val deposito = row.string("WhsCode")
            val entregue = row.decimal("Quantity")
            require(entregue.signum() > 0) { "Quantidade da nota inválida" }
            val gerenciado = row.string("ManBtchNum") == "Y"
            if (row.int("BaseType") == 15) bloqueios += Bloqueio("ORIGEM_ENTREGA_NAO_VERIFICADA", "A origem por entrega da linha $numero ainda não foi validada.")
            if (row.decimal("InvQty").compareTo(entregue) != 0) bloqueios += Bloqueio("UNIDADE_NAO_VERIFICADA", "A conversão de unidade da linha $numero ainda não foi validada.")
            if (row.string("ManSerNum") == "Y") bloqueios += Bloqueio("SERIE_NAO_SUPORTADA", "A linha $numero é gerenciada por número de série.")
            if (row.string("BinActivat") == "Y") bloqueios += Bloqueio("POSICAO_NAO_SUPORTADA", "O depósito da linha $numero usa posições de estoque.")
            val porRetorno = retornos.filter { it.int("BaseLine") == numero }.groupBy { it.int("DocEntry") to it.int("LineNum") }
            var devolvido = BigDecimal.ZERO
            val lotesDevolvidos = mutableMapOf<String, BigDecimal>()
            porRetorno.values.forEach { grupo ->
                val primeiro = grupo.first()
                val quantidade = primeiro.decimal("Quantity")
                if (quantidade.signum() <= 0) bloqueios += Bloqueio("RETORNO_DIVERGENTE", "A quantidade devolvida da linha $numero é inválida.")
                devolvido += quantidade
                // a devolucao da filial 2 entra no 500.05, nao no deposito da nota; os lotes seguem o deposito da devolucao
                val depositoRetorno = primeiro.string("WhsCode")
                if (primeiro.decimal("InvQty").compareTo(quantidade) != 0 || primeiro.string("ItemCode") != item ||
                    (depositoRetorno != deposito && depositoRetorno != depositoDevolucao))
                    bloqueios += Bloqueio("RETORNO_DIVERGENTE", "A devolução vinculada à linha $numero possui unidade, item ou depósito divergente.")
                if (gerenciado) {
                    var soma = BigDecimal.ZERO
                    grupo.forEach { movimento ->
                        val lote = movimento["BatchNum"]?.toString()
                        if (lote.isNullOrBlank() || movimento["BatchQty"] == null || movimento["Direction"]?.toString() != "0" ||
                            movimento["BatchItem"]?.toString() != item || movimento["BatchWhs"]?.toString() != depositoRetorno) {
                            bloqueios += Bloqueio("LOTE_RETORNO_DIVERGENTE", "Não foi possível conferir os lotes devolvidos da linha $numero.")
                        } else {
                            val qtd = movimento.decimal("BatchQty")
                            if (qtd.signum() <= 0) bloqueios += Bloqueio("LOTE_RETORNO_DIVERGENTE", "A quantidade devolvida do lote da linha $numero é inválida.")
                            soma += qtd
                            lotesDevolvidos[lote] = (lotesDevolvidos[lote] ?: BigDecimal.ZERO) + qtd
                        }
                    }
                    if (soma.compareTo(quantidade) != 0) bloqueios += Bloqueio("LOTE_RETORNO_DIVERGENTE", "Os lotes devolvidos da linha $numero não fecham com a quantidade da devolução.")
                }
            }
            val originais = mutableMapOf<String, BigDecimal>()
            if (gerenciado) {
                movimentos.filter { it.int("BaseLinNum") == numero }.forEach { movimento ->
                    val lote = movimento["BatchNum"]?.toString()
                    if (lote.isNullOrBlank() || movimento.string("ItemCode") != item || movimento.string("WhsCode") != deposito || movimento.string("Direction") != "1") {
                        bloqueios += Bloqueio("LOTE_ORIGEM_DIVERGENTE", "Não foi possível conferir os lotes originais da linha $numero.")
                    } else {
                        val quantidade = movimento.decimal("Quantity")
                        if (quantidade.signum() <= 0) bloqueios += Bloqueio("LOTE_ORIGEM_DIVERGENTE", "A quantidade original do lote da linha $numero é inválida.")
                        originais[lote] = (originais[lote] ?: BigDecimal.ZERO) + quantidade
                    }
                }
                if (originais.values.fold(BigDecimal.ZERO, BigDecimal::add).compareTo(entregue) != 0 || lotesDevolvidos.keys.any { it !in originais })
                    bloqueios += Bloqueio("LOTE_ORIGEM_DIVERGENTE", "Os lotes da linha $numero não fecham com a nota e as devoluções.")
                // Batch identity is (ItemCode, DistNumber) -> OBTN.AbsEntry; it must resolve to exactly one record.
                (originais.keys + lotesDevolvidos.keys).forEach { lote ->
                    val total = identidades[item to lote] ?: 0
                    if (total != 1) bloqueios += Bloqueio("IDENTIDADE_LOTE_NAO_VERIFICADA",
                        "O lote $lote da linha $numero não tem identidade única no SAP ($total cadastros encontrados).")
                }
            }
            val lotes = originais.toSortedMap().map { (lote, quantidade) ->
                val retornado = lotesDevolvidos[lote] ?: BigDecimal.ZERO
                if (retornado > quantidade) bloqueios += Bloqueio("SALDO_LOTE_NEGATIVO", "O saldo do lote $lote da linha $numero é inconsistente.")
                LoteDisponivelDevolucao(lote, quantidade, retornado, quantidade - retornado)
            }
            if (devolvido > entregue) bloqueios += Bloqueio("SALDO_LINHA_NEGATIVO", "O saldo da linha $numero é inconsistente.")
            LinhaDisponivelDevolucao(numero, item, row["Dscription"]?.toString(), row["unitMsr"]?.toString(), gerenciado,
                entregue, devolvido, entregue - devolvido, row.decimal("LineTotal").divide(entregue, 6, RoundingMode.HALF_UP), lotes)
        }.sortedBy { it.linha }
        val devolvidoDaNota = devolvidoNoContrato.ler()
        // cancelada ou fora da venda futura nao vem na consulta, e ja esta bloqueada acima
        if (devolvidoDaNota == null && bloqueios.none { it.codigo in setOf("NAO_ENTREGA_VF", "NOTA_CANCELADA") })
            bloqueios += Bloqueio("DEVOLVIDO_NAO_VERIFICADO", "Não foi possível conferir quanto desta nota já foi devolvido.")
        val disponiveis = comDevolucaoSemVinculo(copiadas, devolvidoDaNota)
        val valores = baseValores(linhas) { nome -> consulta(nome) }
        val canonico = buildString {
            fun campo(value: Any?) { val texto = value?.toString() ?: ""; append(texto.length).append(':').append(texto) }
            campo(contrato); campo(nota)
            disponiveis.forEach { linha ->
                campo(linha.linha); campo(linha.item); campo(linha.gerenciadoPorLote)
                campo(linha.entregue); campo(linha.devolvido); campo(linha.disponivel); campo(linha.precoUnitario)
                campo(linha.lotes.size)
                linha.lotes.forEach { lote -> campo(lote.lote); campo(lote.entregue); campo(lote.devolvido); campo(lote.disponivel) }
            }
            bloqueios.distinct().sortedWith(compareBy({ it.codigo }, { it.mensagem })).forEach { campo(it.codigo); campo(it.mensagem) }
            campo(valores != null)
            valores?.let { base ->
                campo(base.casas); campo(base.freteNota); campo(base.freteSemLinha); campo(base.ajusteTributos)
                base.linhas.forEach {
                    campo(it.linha); campo(it.mercadoria); campo(it.frete); campo(it.tributos)
                    campo(it.preco); campo(it.deducao); campo(it.deducaoFrete)
                }
            }
        }
        val versao = sha256Hex(canonico)
        return ItensDevolucao(contrato, nota, invoice.docNum, versao, disponiveis, bloqueios.distinct(), valores)
    }

    /**
     * The lines count only the returns copied from the invoice. What the contract balance also counts as returned from it (a return
     * without base document reconciled with it, contract 100) comes off the lines of the item, in order: which line and which batch
     * came back is unknown, so the batches keep their quantities and the line sets the limit.
     */
    private fun comDevolucaoSemVinculo(linhas: List<LinhaDisponivelDevolucao>, devolvido: DevolvidoDaNota?): List<LinhaDisponivelDevolucao> {
        val resta = devolvido?.itens.orEmpty().associate { it.item to it.devolvido }.toMutableMap()
        linhas.forEach { l -> resta[l.item]?.let { resta[l.item] = it - l.devolvido.min(l.entregue) } }
        return linhas.map { l ->
            val parte = (resta[l.item] ?: BigDecimal.ZERO).min(l.disponivel).max(BigDecimal.ZERO)
            if (parte.signum() == 0) return@map l
            resta[l.item] = resta.getValue(l.item) - parte
            l.copy(devolvido = l.devolvido + parte, disponivel = l.disponivel - parte)
        }
    }

    /**
     * Evidence-based check: a non-cancelled ORIN/ORDN of the same customer, dated on or
     * after the invoice, with an UNBASED line for one of the invoice's items (a line based on an invoice, delivery or
     * return already has its own link and is not evidence). Such a
     * document may be an unlinked return of this NF, so it blocks. A query failure blocks too.
     */
    private fun devolucoesIndiretas(consulta: () -> List<Map<String, Any?>>): List<Bloqueio> {
        val linhas = try { consulta() } catch (e: Exception) {
            return listOf(Bloqueio("DEVOLUCAO_INDIRETA_NAO_VERIFICADA", "Não foi possível verificar devoluções sem vínculo com a nota."))
        }
        if (linhas.isEmpty()) return emptyList()
        val documentos = linhas.map { (if (it.string("Tipo") == "ORDN") "devolução" else "nota de crédito") + " nº " + it.string("DocNum") }
            .distinct().sorted()
        val lista = documentos.take(10).joinToString(", ") + if (documentos.size > 10) " e mais ${documentos.size - 10}" else ""
        return listOf(Bloqueio("DEVOLUCAO_INDIRETA_NAO_VERIFICADA",
            "O cliente tem devoluções de itens desta nota sem vínculo direto com ela ($lista). Confira no SAP antes de devolver pelo portal."))
    }

    /**
     * Inputs of the money estimate. Merchandise = INV1.LineTotal less its share of the header discount; freight = the
     * line freight (INV13), which SAP copies proportionally to a based ORIN (HMG: ORIN 143787 got 22/40 of NF 152217's
     * 640); taxes = whatever DocTotal holds beyond lines and freight (taxes outside the price, ICMS desonerado, rounding),
     * apportioned by line value. Returns null when any input is missing or inconsistent.
     */
    private fun baseValores(linhas: List<Map<String, Any?>>, consulta: (String) -> List<Map<String, Any?>>): BaseValoresDevolucao? = try {
        val cabecalho = consulta("devolucao-v2-valores").single()
        val casas = cabecalho.int("SumDec").also { require(it in 0..6) }
        val totalLinhas = cabecalho.decimal("TotalLinhas")
        val desconto = cabecalho.decimal("DiscSum")
        val freteNota = cabecalho.decimal("TotalExpns")
        val fretes = consulta("devolucao-v2-frete-linhas").associate { it.int("LineNum") to it.decimal("Frete") }
        require(linhas.fold(BigDecimal.ZERO) { soma, row -> soma + row.decimal("LineTotal") }.compareTo(totalLinhas) == 0)
        require(fretes.keys.all { numero -> linhas.any { it.int("LineNum") == numero } })
        val ajuste = cabecalho.decimal("DocTotal") - (totalLinhas - desconto) - freteNota
        require(totalLinhas.signum() > 0 || (desconto.signum() == 0 && ajuste.signum() == 0))
        fun rateio(valor: BigDecimal, linha: BigDecimal) =
            if (totalLinhas.signum() == 0) BigDecimal.ZERO else valor.multiply(linha).divide(totalLinhas, casas, RoundingMode.HALF_UP)
        val deducoes = consulta("devolucao-v2-deducoes").associateBy { it.int("LineNum") to it.string("Parte") }
        // only when the deduction explains the whole difference; any other tax keeps the apportioned estimate
        val deducaoExplica = deducoes.values.fold(ajuste) { soma, it -> soma + it.decimal("Deducao") }.signum() == 0
        fun fator(chave: Pair<Int, String>, base: BigDecimal): BigDecimal? {
            val deducao = deducoes[chave] ?: return BigDecimal.ZERO
            if (base.signum() == 0) return null
            val valor = deducao.decimal("Deducao")
            val taxa = deducao.decimal("Taxa").movePointLeft(2)
            // reduced base (interstate 12%): the effective share is the one the invoice shows
            return if (base.multiply(taxa).setScale(casas, RoundingMode.HALF_UP).compareTo(valor) == 0) taxa
                else valor.divide(base, 12, RoundingMode.HALF_UP)
        }
        val porLinha = linhas.map { row ->
            val numero = row.int("LineNum")
            val total = row.decimal("LineTotal")
            val mercadoria = (total - rateio(desconto, total)).setScale(casas, RoundingMode.HALF_UP)
            val frete = (fretes[numero] ?: BigDecimal.ZERO).setScale(casas, RoundingMode.HALF_UP)
            val preco = row["PriceBefDi"]?.toString()?.toBigDecimal()?.let {
                it.multiply(BigDecimal.ONE - (row["DiscPrcnt"]?.toString()?.toBigDecimal() ?: BigDecimal.ZERO).movePointLeft(2))
            }?.takeIf { it.multiply(row.decimal("Quantity")).setScale(casas, RoundingMode.HALF_UP).compareTo(mercadoria) == 0 }
            ValorLinhaDevolucao(numero, mercadoria, frete, rateio(ajuste, total), preco,
                fator(numero to "MERCADORIA", mercadoria), fator(numero to "FRETE", frete))
        }.sortedBy { it.linha }.let { lista ->
            if (deducaoExplica && lista.all { it.deducao != null && it.deducaoFrete != null })
                lista.map { it.copy(tributos = BigDecimal.ZERO.setScale(casas)) }
            else lista.map { it.copy(deducao = null, deducaoFrete = null) }
        }
        val freteSemLinha = freteNota - fretes.values.fold(BigDecimal.ZERO, BigDecimal::add)
        require(freteSemLinha.signum() >= 0)
        BaseValoresDevolucao(casas, freteNota, freteSemLinha, ajuste, porLinha)
    } catch (e: Exception) {
        null
    }

    private fun Map<String, Any?>.string(chave: String): String = requireNotNull(this[chave]) { "Campo ausente na consulta: $chave" }.toString()
    private fun Map<String, Any?>.int(chave: String) = string(chave).toInt()
    private fun Map<String, Any?>.decimal(chave: String) = string(chave).toBigDecimal()
}
