package br.andrew.sap.services.comercial

import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.self.vendafutura.EventoContrato
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import br.andrew.sap.services.rastreio.CarimboPortal
import br.andrew.sap.services.rastreio.EventoContratoService
import br.andrew.sap.services.rastreio.HistoricoContratoService
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * O que uma equalizacao decidiu fazer, gravado antes da primeira devolucao. [mantido] = valor dos titulos que ficam:
 * se ele ou o [total] do contrato mudar, o plano nao vale mais.
 */
data class PlanoEqualizacaoGravado(val operacao: String, val total: BigDecimal, val mantido: BigDecimal,
                                   val devolver: List<Int>, val novos: List<NovoTituloEqualizacao>) {
    internal fun texto() = listOf("v1", centavos(total), centavos(mantido), devolver.joinToString(","),
        novos.joinToString(",") { "${it.vencimento.replace("-", "")}:${centavos(it.valor)}" }).joinToString("|")

    companion object {
        private fun centavos(v: BigDecimal) = v.setScale(2, RoundingMode.HALF_UP).unscaledValue().toString()
        private fun reais(v: String) = BigDecimal(v.toBigInteger(), 2)

        internal fun ler(operacao: String, texto: String): PlanoEqualizacaoGravado {
            val p = texto.split('|')
            require(p.size == 5 && p[0] == "v1") { "Plano de equalização $operacao ilegível" }
            fun itens(s: String) = s.split(',').filter { it.isNotEmpty() }
            return PlanoEqualizacaoGravado(operacao, reais(p[1]), reais(p[2]), itens(p[3]).map { it.toInt() }, itens(p[4]).map {
                val (data, valor) = it.split(':')
                NovoTituloEqualizacao(LocalDate.parse(data, DateTimeFormatter.BASIC_ISO_DATE).toString(), reais(valor))
            })
        }
    }
}

/**
 * Plano da equalizacao no historico do contrato (@AR_CF_EVENTO). Diferente do [HistoricoContratoService], a gravacao e
 * sincrona e obrigatoria: sem o plano gravado a operacao nao comeca. O campo tem 254 caracteres, entao o plano vai em
 * partes "i/n:texto", todas no mesmo changeset (ou entram todas ou nenhuma).
 */
@Service
class PlanosEqualizacaoService(
    private val eventos: EventoContratoService,
    private val batch: BatchService,
    private val odbc: OdbcClient,
) {
    fun gravar(contrato: Int, total: BigDecimal, mantido: BigDecimal, devolver: List<Int>, novos: List<NovoTituloEqualizacao>): PlanoEqualizacaoGravado {
        val id = UUID.randomUUID().toString().replace("-", "").take(16)
        // vira a marca dos adiantamentos novos; contrato-primeira-emissao.sql reconhece a equalizacao pelo comeco "equalizar"
        val plano = PlanoEqualizacaoGravado("equalizar:$contrato:$id", total, mantido, devolver, novos)
        val partes = plano.texto().chunked(240)
        val agora = CarimboPortal.agora()
        val autor = CarimboPortal.atual() ?: HistoricoContratoService.SISTEMA
        val lote = BatchList()
        partes.forEachIndexed { i, parte ->
            lote.add(BatchMethod.POST, mapOf(
                "Code" to "EQP-$id-${i + 1}", "Name" to HistoricoContratoService.PLANO_EQUALIZACAO,
                "U_Contrato" to contrato, "U_Tipo" to HistoricoContratoService.PLANO_EQUALIZACAO,
                "U_Nome" to autor.nome.take(100), "U_Usuario" to autor.usuario.take(100),
                "U_Data" to agora.toLocalDate().toString(), "U_Hora" to agora.toLocalTime().format(HORA),
                "U_Detalhe" to "${i + 1}/${partes.size}:$parte"), eventos)
        }
        batch.run(lote)
        return plano
    }

    fun ultimo(contrato: Int): PlanoEqualizacaoGravado? {
        val linhas = eventos.getAll(EventoContrato::class.java, Filter(
            Predicate("U_Contrato", contrato, Condicao.EQUAL),
            Predicate("U_Tipo", HistoricoContratoService.PLANO_EQUALIZACAO, Condicao.EQUAL)))
        val (id, partes) = linhas.groupBy { it.Code.removePrefix("EQP-").substringBefore('-') }.entries
            .maxByOrNull { (_, l) -> l.maxOf { "${it.U_Data?.take(10)} ${it.U_Hora}" } } ?: return null
        val textos = partes.associate { l ->
            val detalhe = l.U_Detalhe ?: throw IllegalStateException("Plano de equalização $id ilegível")
            detalhe.substringBefore('/').toInt() to detalhe
        }
        val quantidade = textos.values.first().substringAfter('/').substringBefore(':').toInt()
        check(textos.size == quantidade) { "Plano de equalização $id incompleto" }
        return PlanoEqualizacaoGravado.ler("equalizar:$contrato:$id",
            (1..quantidade).joinToString("") { textos.getValue(it).substringAfter(':') })
    }

    /** Parcela do plano -> DocEntry do adiantamento ja gravado para ela. */
    fun emitidos(plano: PlanoEqualizacaoGravado): Map<Int, Int> =
        odbc.consultar(SqlResource.carregar("odbc/adiantamentos-da-operacao.sql"), mapOf("operacao" to plano.operacao), 100).rows
            .associate { it["Operacao"].toString().substringAfterLast('|').toInt() to it["DocEntry"].toString().toBigDecimal().intValueExact() }

    companion object {
        private val HORA = DateTimeFormatter.ofPattern("HH:mm:ss")
    }
}
