package br.andrew.sap.services.comercial.correcao

import br.andrew.sap.services.comercial.CodigoReclassificacao
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.math.BigDecimal

/** [lancamentos] = estornos que a propria correcao gravou (Ref2 = codigo da marca). [concluida] = terminou e foi conferida. */
data class MarcaCorrecao(val gravada: Boolean, val lancamentos: List<Int>, val concluida: Boolean = false)

data class PeriodoHoje(val data: String, val aberto: Boolean)

/** Leituras da correcao de pendencias (somente SELECT, pelo sap-odbc), em lote para a lista inteira caber no tempo do proxy. */
@Component
class CorrecaoPendenciaConsulta(
    private val odbc: OdbcClient,
    @Value("\${venda-futura.conta-controle:}") private val contaControle: String,
    @Value("\${venda-futura.conta-adiantamento:}") private val contaAdiantamento: String,
    @Value("\${venda-futura.adiantamento-item:}") private val itemApropriacao: String,
) {
    fun periodo(): PeriodoHoje {
        val linha = consultar("periodo", emptyMap()).single()
        return PeriodoHoje(linha["Hoje"].toString().take(10),
            linha["Situacao"]?.toString() == "N" && linha.inteiro("Periodos") == 1)
    }

    /** Destes lancamentos, os de mes bloqueado: o SAP nao deixa trocar o codigo. */
    fun mesesBloqueados(lancamentos: Collection<Int>): Set<Int> = CodigoReclassificacao.mesesBloqueados(odbc, lancamentos)

    fun marcas(itens: List<CorrecaoPendencia>): Map<String, MarcaCorrecao> {
        if (itens.isEmpty()) return emptyMap()
        val linhas = consultar("marcas", mapOf("codigos" to itens.flatMap { listOf(it.codigoMarca, it.codigoConclusao) })).groupBy { it["Codigo"].toString() }
        return itens.associate { item ->
            val (marca, lancamentos) = linhas[item.codigoMarca].orEmpty().partition { it["Lancamento"] == null }
            item.id to MarcaCorrecao(marca.isNotEmpty(), lancamentos.map { it.inteiro("Lancamento") },
                linhas[item.codigoConclusao].orEmpty().isNotEmpty())
        }
    }

    /**
     * Estado atual de cada item. As partidas cobrem os documentos achados, os esperados (um documento cancelado some da
     * primeira consulta, mas suas linhas ainda contam) e os lancamentos da propria correcao. Documentos, situacao e partidas sao
     * lidos juntos; so as partidas de um documento fora do esperado precisam de outra ida.
     */
    fun fotos(itens: List<CorrecaoPendencia>, marcas: Map<String, MarcaCorrecao> = emptyMap()): Map<String, Foto> {
        if (itens.isEmpty()) return emptyMap()
        check(contaControle.isNotBlank() && contaAdiantamento.isNotBlank() && contaAdiantamento != "none") {
            "Configure venda-futura.conta-controle e venda-futura.conta-adiantamento"
        }
        val leituraDocumentos = Leitura { consultar("documentos", mapOf(
            "notas" to itens.flatMap { it.notas }.distinct().ifEmpty { listOf(-1) },
            "adiantamentos" to itens.flatMap { it.adiantamentos }.distinct().ifEmpty { listOf(-1) })) }
        val leituraStatus = Leitura {
            itens.filter { it.esperado.statusContrato != null }.map { it.contrato }.distinct().ifEmpty { null }
                ?.let { contratos -> consultar("status", mapOf("contratos" to contratos)).associate { it.inteiro("Contrato") to it["Status"]?.toString() } }
                .orEmpty()
        }
        val passos = itens.filter { it.classe == ClasseCorrecao.APROPRIACAO_NOTA_ERRADA }
            .associate { it.id to Leitura { runCatching { PlanejadorCorrecao.lerNotaErrada(it) }.getOrNull()?.let(::passoCliente) } }
        val esperados = itens.flatMap { item ->
            item.esperado.documentos.filter { it.temPartidas }.map { it.transId } + marcas[item.id]?.lancamentos.orEmpty()
        }.toSet()
        val leituraPartidas = Leitura { partidas(esperados) }
        val documentos = leituraDocumentos.ler()
            .groupBy({ it.inteiro("Dono") to (it["Tipo"] == "ODPI") }) {
                DocumentoFoto(it["Tipo"].toString(), it.inteiro("DocEntry"), it["DocNum"]?.toString(), it.inteiro("TransId"),
                    it.decimal("Valor"), it["Contrato"]?.toString()?.toBigDecimal()?.intValueExact(), it["Marca"]?.toString())
            }
        val porItem = itens.associate { item ->
            item.id to (item.notas.flatMap { documentos[it to false].orEmpty() } + item.adiantamentos.flatMap { documentos[it to true].orEmpty() })
        }
        val idsPorItem = itens.associate { item ->
            item.id to ((porItem.getValue(item.id) + item.esperado.documentos).filter { it.temPartidas }.map { it.transId } +
                marcas[item.id]?.lancamentos.orEmpty()).toSet()
        }
        val novas = partidas(idsPorItem.values.flatten().toSet() - esperados)
        val status = leituraStatus.ler()
        val linhas = (leituraPartidas.ler() + novas).groupBy { it.inteiro("TransId") }
        return itens.associate { item ->
            val doItem = idsPorItem.getValue(item.id).flatMap { linhas[it].orEmpty() }
            val partidas = doItem.groupBy { it.inteiro("TransId") to it.inteiro("Linha") }.map { (chave, repeticoes) ->
                val l = repeticoes.first()
                PartidaFoto(chave.first, chave.second, l["Conta"].toString(), l["Parceiro"] == "S", l.decimal("Debito"), l.decimal("Credito"),
                    l.decimal("AbertoDebito"), l.decimal("AbertoCredito"),
                    repeticoes.filter { it["Conciliacao"] != null }.map { it.inteiro("Conciliacao") }.distinct().sorted())
            }
            val conciliacoes = doItem.filter { it["Conciliacao"] != null }.distinctBy { it.inteiro("Conciliacao") }.map {
                ConciliacaoFoto(it.inteiro("Conciliacao"), it.inteiro("TipoConciliacao"), it["Membros"].toString().split(','))
            }
            item.id to Foto(porItem.getValue(item.id), partidas, conciliacoes,
                item.contrato.takeIf { item.esperado.statusContrato != null }?.let { status[it] }, passos[item.id]?.ler())
        }
    }

    /** O que a pessoa ja fez no cliente SAP, os vencimentos que o periodo de hoje aceita e o efeito dos lancamentos por conta. */
    private fun passoCliente(e: PlanejadorCorrecao.NotaErrada): PassoCliente {
        val linhas = consultar("cliente", mapOf("conciliacao" to e.conciliacao.numero, "transferencia" to e.transferencia,
            "apropriacao" to e.apropriacao.docEntry, "nota" to e.nota.docEntry)).groupBy { it["Tipo"].toString() }
        fun de(tipo: String) = linhas[tipo].orEmpty()
        fun data(tipo: String) = de(tipo).single()["Data"].toString()
        return PassoCliente(e.conciliacao.numero, e.transferencia, data("HOJE"), de("CANCELAMENTO").map { it["Data"].toString() },
            de("ESTORNO").map { it.inteiro("Numero") to it["Data"].toString() }, data("TRANSFERENCIA"),
            de("INICIO_VENCIMENTO").single()["Nome"].toString(), data("INICIO_VENCIMENTO"), data("FIM_VENCIMENTO"),
            de("LANCAMENTO").map { it.inteiro("Numero") }.toSet(), de("EFEITO").associate { it["Nome"].toString() to it.decimal("Valor") },
            de("FILIAL_BLOQUEADA").isNotEmpty())
    }

    private fun partidas(ids: Set<Int>) = if (ids.isEmpty()) emptyList() else
        consultar("partidas", mapOf("ids" to ids.toList(), "contas" to listOf(contaControle, contaAdiantamento)))

    /** Itens com entrega liquida diferente do contratado; vazio = tudo entregue. */
    fun itensPendentes(contrato: Int): List<String> {
        check(itemApropriacao.isNotBlank()) { "Configure venda-futura.adiantamento-item" }
        return consultar("entregas", mapOf("contrato" to contrato, "apropriacao" to itemApropriacao)).map { it["Item"].toString() }
    }

    fun decisoes(contratos: Collection<Int>): Map<Int, DecisaoContrato> {
        if (contratos.isEmpty()) return emptyMap()
        return consultar("decisoes", mapOf("codigos" to contratos.map(DecisaoContratoService::codigo))).associate {
            val contrato = it.inteiro("Contrato")
            contrato to DecisaoContrato(contrato, it["Motivo"]?.toString(), it["Nome"]?.toString(), it["Data"]?.toString(), it["Hora"]?.toString())
        }
    }

    /** Notas e devolucoes que as rotinas pulam hoje em cada contrato; quem nao tem nenhuma nao aparece. */
    fun pulados(contratos: Collection<Int>): Map<Int, Int> = if (contratos.isEmpty()) emptyMap() else
        consultar("pulados", mapOf("contratos" to contratos.toList())).associate { it.inteiro("Contrato") to it.inteiro("Documentos") }

    private fun consultar(nome: String, params: Map<String, Any?>) =
        odbc.consultar(SqlResource.carregar("odbc/correcao-pendencias-$nome.sql"), params, 10000).rows

    private fun Map<String, Any?>.inteiro(campo: String): Int =
        requireNotNull(this[campo]) { "Campo $campo ausente na consulta" }.toString().toBigDecimal().intValueExact()
    private fun Map<String, Any?>.decimal(campo: String): BigDecimal =
        requireNotNull(this[campo]) { "Campo $campo ausente na consulta" }.toString().toBigDecimal()
}
