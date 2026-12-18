package br.andrew.sap.services.comercial.devolucao.v2

import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.enums.Cancelled
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest

/** Read-only snapshot. Any provenance not established by the queries is explicitly blocked. */
@Service
class DisponibilidadeDevolucaoEntrega(private val invoices: InvoiceService, private val odbc: OdbcClient) {
    fun casasQuantidade(): Int {
        val rows = odbc.consultar(SqlResource.carregar("odbc/devolucao-v2-precisao.sql"), emptyMap(), 2).rows
        require(rows.size == 1) { "Não foi possível determinar a precisão de quantidade do SAP" }
        return rows.single().int("QtyDec").also { require(it in 0..10) { "Precisão de quantidade inválida" } }
    }

    fun consultar(contrato: Int, nota: Int, usuario: User): ItensDevolucao {
        val invoice = invoices.getById(nota).tryGetValue<Invoice>()
        require(invoice.U_venda_futura == contrato) { "A nota não pertence ao contrato informado" }
        val filial = invoice.getBPL_IDAssignedToInvoice()
        require("admin" in usuario.roles || filial.toIntOrNull() in usuario.bussinesPlace) { "Você não tem acesso à filial da nota" }
        val bloqueios = mutableListOf<Bloqueio>()
        if (invoice.U_entrega_vf != 1) bloqueios += Bloqueio("NAO_ENTREGA_VF", "A nota não é uma entrega de venda futura.")
        if (invoice.Cancelled == Cancelled.tYES) bloqueios += Bloqueio("NOTA_CANCELADA", "A nota está cancelada.")
        // Direct RIN1 links cannot rule out an indirect or unbased return in SAP.
        bloqueios += Bloqueio("DEVOLUCAO_INDIRETA_NAO_VERIFICADA", "Não foi possível excluir devoluções indiretas ou sem vínculo com a nota.")
        val params = mapOf("nota" to nota)
        fun consulta(nome: String) = odbc.consultar(SqlResource.carregar("odbc/$nome.sql"), params, 10000).rows
        val linhas = consulta("devolucao-v2-linhas")
        val movimentos = consulta("devolucao-v2-lotes-nota")
        val retornos = consulta("devolucao-v2-retornos")
        require(linhas.isNotEmpty()) { "Não foi possível obter as linhas da nota" }
        val numeros = linhas.map { it.int("LineNum") }.toSet()
        val numerosNota = invoice.DocumentLines.mapNotNull { it.LineNum }.toSet()
        if (numerosNota != numeros)
            bloqueios += Bloqueio("LINHAS_INCOMPLETAS", "Não foi possível conferir todas as linhas da nota.")
        if (numeros.size != linhas.size || retornos.any { it.int("BaseLine") !in numeros })
            bloqueios += Bloqueio("LINHAS_DIVERGENTES", "As linhas da nota ou das devoluções estão inconsistentes.")
        val disponiveis = linhas.map { row ->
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
                if (primeiro.decimal("InvQty").compareTo(quantidade) != 0 || primeiro.string("ItemCode") != item || primeiro.string("WhsCode") != deposito)
                    bloqueios += Bloqueio("RETORNO_DIVERGENTE", "A devolução vinculada à linha $numero possui unidade, item ou depósito divergente.")
                if (gerenciado) {
                    var soma = BigDecimal.ZERO
                    grupo.forEach { movimento ->
                        val lote = movimento["BatchNum"]?.toString()
                        if (lote.isNullOrBlank() || movimento["BatchQty"] == null || movimento["Direction"]?.toString() != "0" ||
                            movimento["BatchItem"]?.toString() != item || movimento["BatchWhs"]?.toString() != deposito) {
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
                // SAP batch identity and cancellation/reversal movements still need independent evidence.
                bloqueios += Bloqueio("IDENTIDADE_LOTE_NAO_VERIFICADA", "A identidade e o histórico dos lotes da linha $numero ainda não foram validados.")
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
        }
        val versao = MessageDigest.getInstance("SHA-256").digest(canonico.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return ItensDevolucao(contrato, nota, invoice.docNum, versao, disponiveis, bloqueios.distinct())
    }

    private fun Map<String, Any?>.string(chave: String): String = requireNotNull(this[chave]) { "Campo ausente na consulta: $chave" }.toString()
    private fun Map<String, Any?>.int(chave: String) = string(chave).toInt()
    private fun Map<String, Any?>.decimal(chave: String) = string(chave).toBigDecimal()
}
