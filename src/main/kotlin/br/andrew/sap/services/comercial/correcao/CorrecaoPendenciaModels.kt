package br.andrew.sap.services.comercial.correcao

import br.andrew.sap.services.comercial.emReais
import br.andrew.sap.services.comercial.operacao.ErroComCodigo
import java.math.BigDecimal
import java.math.RoundingMode

/** Tipos de correcao da lista fixa. Cada um tem uma receita so (PlanejadorCorrecao). */
enum class ClasseCorrecao(val titulo: String) {
    DEVOLUCAO_APROPRIADA("Nota devolvida com adiantamento ainda consumido"),
    DEVOLUCAO_SEM_APROPRIACAO("Nota devolvida com reclassificação em aberto"),
    RECREDITO_SEM_CONCILIACAO("Devolução antiga com lançamentos não conciliados"),
    APROPRIACAO_DUPLICADA("Entrega apropriada em duplicidade"),
    AJUSTE_SPREAD("Entrega parada por diferença de centavos"),
    ADIANTAMENTO_PAGO_A_MENOR("Adiantamento pago com centavos a menos"),
    ADIANTAMENTO_CENTAVOS_NAO_PAGO("Adiantamento de centavos não pago"),
    ENTREGA_SEM_APROPRIACAO("Entrega coberta pelo adiantamento e não apropriada"),
    DEVOLUCAO_AVULSA("Nota devolvida fora do sistema, sem vínculo com o contrato"),
    DEVOLUCAO_SEM_RECLASSIFICACAO("Devolução parada na rotina automática"),
    ENTREGA_CANCELADA_APROPRIADA("Entrega cancelada com adiantamento ainda consumido"),
    ENTREGA_CANCELADA_RECLASSIFICADA("Entrega cancelada com a reclassificação ainda em aberto"),
    APROPRIACAO_NOTA_ERRADA("Adiantamento apropriado na nota errada"),
    STATUS_CONTRATO("Situação do contrato diferente das entregas");

    /** Classes limitadas a [LIMITE_CENTAVOS]: o sistema so absorve centavos. */
    val centavos: Boolean get() = this == AJUSTE_SPREAD || this == ADIANTAMENTO_PAGO_A_MENOR || this == ADIANTAMENTO_CENTAVOS_NAO_PAGO
}

/** Teto fixo, de proposito fora das propriedades: acima disso centavo nao e centavo. */
val LIMITE_CENTAVOS: BigDecimal = BigDecimal("0.10")

/**
 * Documento ativo ligado a nota (ou ao adiantamento) da correcao. [tipo]: NOTA, NOTA_CANCELADA (a unica que nao esta ativa), ORIN, APROPRIACAO, SAQUE, VFET, VFEC, VFDV,
 * AROU, RECREDITO ou ODPI. No SAQUE, [docEntry] e o adiantamento e [transId] o DocEntry da apropriacao.
 * [marca] = U_vf_estornada da nota ("1" = devolvida) ou U_conciliar_automatico da devolucao ("1" = na fila da rotina).
 */
data class DocumentoFoto(val tipo: String, val docEntry: Int, val docNum: String?, val transId: Int, val valor: BigDecimal,
                         val contrato: Int? = null, val marca: String? = null) {
    val temPartidas get() = tipo != "SAQUE" && tipo != "RECREDITO"
    val nota get() = tipo == "NOTA" || tipo == "NOTA_CANCELADA"
    internal fun chave() = "$tipo $docEntry" + (if (tipo == "SAQUE") " na apropriação $transId" else "")
    internal fun texto() = "nº ${docNum ?: "-"}, lançamento $transId, ${valor.dinheiro().emReais()}, contrato ${contrato ?: "-"}" +
        (if (tipo == "NOTA" || tipo == "ORIN") ", marca ${marca ?: "-"}" else "")
}

/** Linha de lancamento do cliente ([parceiro]) ou de conta de adiantamento, com o saldo em aberto. */
data class PartidaFoto(
    val transId: Int, val linha: Int, val conta: String, val parceiro: Boolean, val debito: BigDecimal, val credito: BigDecimal,
    val abertoDebito: BigDecimal, val abertoCredito: BigDecimal, val conciliacoes: List<Int> = emptyList(),
) {
    val aberta get() = abertoDebito.signum() != 0 || abertoCredito.signum() != 0
    internal fun chave() = "Lançamento $transId/$linha"
    internal fun texto() = "$conta D ${debito.dinheiro().toPlainString()} C ${credito.dinheiro().toPlainString()}, em aberto " +
        "D ${abertoDebito.dinheiro().toPlainString()} C ${abertoCredito.dinheiro().toPlainString()}, conciliações ${conciliacoes.sorted().ifEmpty { "-" }}"
}

/** Conciliacao interna ativa. [tipo] 0 = manual (cancelavel). [partidas] = "TransId/linha" de TODOS os membros. */
data class ConciliacaoFoto(val numero: Int, val tipo: Int, val partidas: List<String>)

/**
 * [ClasseCorrecao.APROPRIACAO_NOTA_ERRADA]: a API do SAP nao aceita data ao cancelar uma conciliacao de mes bloqueado, entao uma
 * pessoa cancela a [conciliacao] no cliente SAP, com a data de hoje, antes da correcao. Datas em aaaa-mm-dd. [estornos] = estornos
 * da [transferencia] (lancamento que a conciliacao gerou), com a data. [lancamentos] e [efeito] (saldo por conta) sao do estorno,
 * do cancelamento da apropriacao errada e da apropriacao nova: juntos, tem de dar zero em cada conta.
 */
data class PassoCliente(
    val conciliacao: Int, val transferencia: Int, val hoje: String, val cancelamentos: List<String>, val estornos: List<Pair<Int, String>>,
    val vencimento: String, val periodo: String, val inicioVencimentos: String, val fimVencimentos: String,
    val lancamentos: Set<Int> = emptySet(), val efeito: Map<String, BigDecimal> = emptyMap(),
    /** @RO_PERIODO_CONTABIL: a validacao do SAP recusa os documentos da filial no mes de hoje. */ val filialBloqueada: Boolean = false,
) {
    /** Motivo para nem comecar hoje: a etapa manual so vale no dia, e desfeita ela nao volta a ser o que era. Nulo = pode. */
    val impedeHoje: String? get() = when {
        filialBloqueada -> "o período contábil da filial está bloqueado"
        hoje.endsWith("-12-31") -> "em 31/12 os lançamentos poderiam ficar em anos diferentes; faça no próximo dia útil"
        else -> null
    }

    /** O que a pessoa faz no SAP antes de aplicar, na ordem. O estorno repete o vencimento da transferencia. */
    val instrucoes: List<String> get() = listOfNotNull(
        if (vencimento in inicioVencimentos..fimVencimentos) null
        else "Antes, a contabilidade ajusta no SAP os vencimentos aceitos no período $periodo, hoje de ${dia(inicioVencimentos)} a " +
            "${dia(fimVencimentos)}, para incluir ${dia(vencimento)}; sem isso o SAP recusa o passo seguinte",
        "No cliente SAP, em Parceiros de negócios > Reconciliações internas > Gerenciar reconciliações anteriores, cancelar a conciliação " +
            "$conciliacao informando a data de hoje, ${dia(hoje)}. Não cancelar mais nada",
        "No mesmo dia, consultar esta lista de novo e aplicar a correção. Se o dia terminar antes disso, parar, não refazer a conciliação " +
            "e avisar o suporte")

    /** Vazio = feita hoje, uma vez so, e hoje da para aplicar. */
    val impedimentos: List<String> get() = listOfNotNull(
        if (cancelamentos == listOf(hoje)) null
        else "A conciliação $conciliacao devia ter sido cancelada hoje (${dia(hoje)}); no SAP: ${cancelamentos.joinToString { dia(it) }.ifEmpty { "sem cancelamento" }}",
        if (estornos.size == 1 && estornos.single().second == hoje) null
        else "O lançamento $transferencia devia ter um só estorno, com a data de hoje (${dia(hoje)}); no SAP: " +
            estornos.joinToString { "${it.first} de ${dia(it.second)}" }.ifEmpty { "nenhum" },
        impedeHoje?.let { "Hoje a correção não pode ser aplicada: $it" })

    private fun dia(data: String) = data.split('-').reversed().joinToString("/")
}

/** Estado no SAP de tudo o que a correcao toca. O esperado vai fixo na lista; o encontrado e lido na hora. */
data class Foto(val documentos: List<DocumentoFoto> = emptyList(), val partidas: List<PartidaFoto> = emptyList(),
                val conciliacoes: List<ConciliacaoFoto> = emptyList(), val statusContrato: String? = null,
                /** So no encontrado e so em [ClasseCorrecao.APROPRIACAO_NOTA_ERRADA]; nao entra em [diferencas]. */ val passoCliente: PassoCliente? = null) {

    fun documentos(vararg tipos: String) = documentos.filter { it.tipo in tipos }
    fun partidas(transId: Int) = partidas.filter { it.transId == transId }.sortedBy { it.linha }

    /** Vazio = igual ao esperado. Qualquer documento, valor, saldo ou conciliacao diferente aparece aqui. */
    fun diferencas(encontrada: Foto): List<String> =
        comparar(documentos.associate { it.chave() to it.texto() }, encontrada.documentos.associate { it.chave() to it.texto() }) +
            comparar(partidas.associate { it.chave() to it.texto() }, encontrada.partidas.associate { it.chave() to it.texto() }) +
            comparar(conciliacoes.associate { "Conciliação ${it.numero}" to it.texto() },
                encontrada.conciliacoes.associate { "Conciliação ${it.numero}" to it.texto() }) +
            comparar(listOfNotNull(statusContrato?.let { "Situação do contrato" to it }).toMap(),
                listOfNotNull(encontrada.statusContrato?.let { "Situação do contrato" to it }).toMap())

    private fun ConciliacaoFoto.texto() = "tipo $tipo com ${partidas.sorted().joinToString(", ")}"

    private fun comparar(esperado: Map<String, String>, encontrado: Map<String, String>): List<String> =
        (esperado.keys + encontrado.keys).sorted().mapNotNull { chave ->
            val e = esperado[chave]; val f = encontrado[chave]
            when {
                e == f -> null
                e == null -> "$chave não era esperado: $f"
                f == null -> "$chave não foi encontrado (esperado: $e)"
                else -> "$chave mudou: esperado $e; encontrado $f"
            }
        }
}

/**
 * Uma linha da lista fixa. [valor] = o que a correcao devolve, concilia ou ajusta. [manter] = DocEntry da apropriacao que
 * fica (duplicidade). [centroCusto] = dimensoes 1 e 2 do ajuste de centavos em conta de resultado.
 * [depoisDe] = correcoes do mesmo contrato que precisam estar aplicadas antes: sao elas que liberam o adiantamento desta.
 * [statusNovo] = situacao que as entregas do contrato pedem; o servico de status recalcula e so grava se concordar.
 */
data class CorrecaoPendencia(
    val id: String, val classe: ClasseCorrecao, val contrato: Int, val valor: BigDecimal, val esperado: Foto,
    val manter: Int? = null, val centroCusto: List<String> = emptyList(),
    val observacao: String? = null, val statusNovo: String? = null, val depoisDe: List<String> = emptyList(),
) {
    /** Chave da linha do historico gravada no mesmo changeset: o SAP recusa a segunda, entao a correcao entra uma vez so. */
    val chaveMarca get() = "CORRECAO-$id"
    val codigoMarca get() = "$chaveMarca-C$contrato"
    /** Segunda linha do historico, gravada quando a correcao terminou: dai em diante o movimento normal do contrato nao a reabre. */
    val chaveConclusao get() = "CORRECAO-OK-$id"
    val codigoConclusao get() = "$chaveConclusao-C$contrato"
    val notas get() = esperado.documentos.filter { it.nota }.map { it.docEntry }
    val adiantamentos get() = esperado.documentos("ODPI").map { it.docEntry }
}

enum class SituacaoCorrecao {
    /** O SAP esta como esperado: pode aplicar. */ PRONTA,
    /** Como esperado, mas antes vem outras correcoes do contrato (so na previa) ou a etapa no cliente SAP ([PassoCliente]). */ AGUARDANDO,
    /** Algo mudou desde o levantamento: nao aplica. */ DIVERGENTE,
    /** Lancamentos gravados, faltam conciliacoes: aplicar de novo termina. */ INCOMPLETA,
    /** Nada a fazer. */ APLICADA,
}

data class ItemPreviaCorrecao(
    val id: String, val classe: ClasseCorrecao, val titulo: String, val contrato: Int, val documento: String, val valor: BigDecimal,
    val situacao: SituacaoCorrecao, val passos: List<String>, val divergencias: List<String>, val observacao: String?,
    /** Correcoes a aplicar antes, quando [SituacaoCorrecao.AGUARDANDO]. */ val aguarda: List<String> = emptyList(),
)

/** Para liberar o contrato para as rotinas: vale o que o historico prova ou o SAP mostra no estado final da correcao. */
enum class AndamentoCorrecao {
    PENDENTE,
    CONCLUIDA,
    /** Terminada no SAP, mas a conclusao ainda nao esta no historico: as rotinas a gravam na proxima leitura delas. */ SEM_REGISTRO,
    /** O SAP nao esta nem como no levantamento nem no estado final, e nao ha marca: mexida a mao. */ SEM_MARCA,
}

/** [impedimento] = motivo que vale para a lista inteira (periodo fechado, estrutura ausente). */
data class PreviaCorrecoes(val habilitada: Boolean, val data: String, val impedimento: String?, val itens: List<ItemPreviaCorrecao>)

/** Decisao de uma pessoa sobre um contrato fora das rotinas, como ficou no historico do contrato. */
data class DecisaoContrato(val contrato: Int, val motivo: String?, val nome: String?, val data: String?, val hora: String?)

/**
 * [motivo] = por que o contrato esta fora das rotinas. [liberado] = tem [decisao] e nenhuma das [correcoesPendentes] (ids da lista
 * no mesmo contrato); as rotinas voltam a mexer nele em ate cinco minutos. [correcoesDivergentes] = as pendentes que um admin pode
 * aceitar como resolvidas a mao no SAP. [correcoesSemRegistro] = ja terminadas no SAP, nada a fazer nelas: falta so a linha do
 * historico, que as rotinas gravam depois da decisao (ou a consulta da lista de correcoes); ate la o contrato nao sai. [documentosPulados] = notas e devolucoes que as rotinas estao pulando agora.
 */
data class ContratoExcluidoPrevia(val contrato: Int, val motivo: String, val documentos: List<DocumentoExcluido>,
                                  val decisao: DecisaoContrato?, val correcoesPendentes: List<String>, val liberado: Boolean,
                                  val correcoesDivergentes: List<String>, val documentosPulados: Int,
                                  val correcoesSemRegistro: List<String> = emptyList(),
                                  /** Id da correcao que resolve o contrato: nao ha decisao a registrar ([ContratoExcluido.resolvidoPor]). */
                                  val resolvidoPor: String? = null,
                                  /** true = fica fora por decisao do usuario e nao aceita outra ([ContratoExcluido.mantidoFora]); nulo nos demais. */
                                  val mantidoFora: Boolean? = null)

/** O SAP nao esta mais como no levantamento: nada foi gravado. */
class CorrecaoDivergenteException(mensagem: String) : IllegalStateException(mensagem), ErroComCodigo {
    override val codigo = "CORRECAO_DIVERGENTE"
}

/** A correcao comecou no SAP e nao terminou: aplicar de novo continua de onde parou. [feito] = o que ja esta gravado. */
class CorrecaoIncompletaException(causa: Throwable, feito: String = "Os lançamentos da correção já foram gravados") : IllegalStateException(
    "$feito, mas a conclusão não terminou. Aplique de novo para continuar. ${causa.message.orEmpty()}", causa), ErroComCodigo {
    override val codigo = "GRAVADO_PARCIAL"
}

internal fun BigDecimal.dinheiro(): BigDecimal = setScale(2, RoundingMode.HALF_UP)
internal fun BigDecimal.igual(outro: BigDecimal) = dinheiro().compareTo(outro.dinheiro()) == 0
internal fun BigDecimal.reais() = emReais()
internal fun Iterable<BigDecimal>.total(): BigDecimal = fold(BigDecimal.ZERO) { s, v -> s + v }.dinheiro()
