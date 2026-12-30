package br.andrew.sap.controllers.comercial

import br.andrew.sap.services.abstracts.SapIndisponivelException
import br.andrew.sap.services.abstracts.nadaEnviado
import br.andrew.sap.infrastructure.log.paraLog
import br.andrew.sap.infrastructure.sha256Hex
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.dto.AutorizacaoPendenteDto
import br.andrew.sap.model.exceptions.CreditException
import br.andrew.sap.model.exceptions.SapGenericException
import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sap.documents.futura.PedidoRetirada
import br.andrew.sap.services.comercial.correcao.Leitura
import br.andrew.sap.services.comercial.operacao.DocumentoGerado
import br.andrew.sap.services.comercial.operacao.OperacaoStore
import br.andrew.sap.services.comercial.operacao.OperacaoVendaFutura
import br.andrew.sap.services.comercial.operacao.SituacaoOperacao
import br.andrew.sap.services.documents.QuotationsService
import br.andrew.sap.services.odbc.OdbcClient
import br.andrew.sap.services.odbc.SqlResource
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Component
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.server.ResponseStatusException
import java.math.BigDecimal
import java.time.Duration
import java.time.OffsetDateTime

/** Nao se sabe se a cotacao da retirada foi criada: 409 com codigo RESULTADO_INCERTO. */
class RetiradaIncertaException(cause: Throwable? = null) :
    RuntimeException("Resultado desconhecido: confira as cotações do contrato antes de repetir.", cause)

/** [nova] = falso quando e a repeticao de um pedido ja respondido: o historico do contrato ja tem o evento. */
class RetiradaCriada(val resposta: ResponseEntity<Any>, val nova: Boolean)

/**
 * A retirada e sincrona e o proxy corta a resposta em cerca de 1,6 s: a cotacao entrava, a tela nao sabia e o segundo clique criava
 * outra. Com a chave da tela ([PedidoRetirada.chave]), o pedido repetido em 24 h recebe a mesma cotacao. Sem chave, como antes.
 *
 * Tudo roda sob a trava do contrato, entao um registro EXECUTANDO encontrado aqui e de uma tentativa que acabou sem resposta. A
 * cotacao dela e procurada no SAP entre as criadas depois do inicio; so quando nao aparece, passada a [carencia] (o SAP ainda pode
 * estar gravando), o pedido roda de novo.
 */
@Component
class RetiradaComChave(private val store: OperacaoStore, private val odbc: OdbcClient, private val cotacoes: QuotationsService) {
    private val logger = LoggerFactory.getLogger(RetiradaComChave::class.java)
    internal var carencia: Duration = Duration.ofMinutes(2)

    /** [criar] chama o bloco que recebe imediatamente antes de gravar no SAP. */
    fun executar(pedido: PedidoRetirada, usuario: User, criar: (gravando: () -> Unit) -> ResponseEntity<Any>): RetiradaCriada {
        val chave = pedido.chave ?: return RetiradaCriada(criar { }, true)
        val id = "retirada:${pedido.docEntryVendaFutura}:$chave"
        reservar(id, chave, pedido, usuario)
        val anterior = store.buscar(id)
        if (anterior?.situacao == SituacaoOperacao.CONCLUIDO) return RetiradaCriada(resposta(anterior), false)
        if (anterior?.situacao == SituacaoOperacao.EXECUTANDO)
            encontrar(anterior, pedido)?.let { return RetiradaCriada(resposta(it), true) }

        val base = Leitura { base() }
        var registro: OperacaoVendaFutura? = null
        val resposta = try {
            criar {
                val executando = OperacaoVendaFutura(id, TIPO, pedido.docEntryVendaFutura, SituacaoOperacao.EXECUTANDO,
                    usuario.name ?: usuario.userName, documentos = base.ler())
                store.salvar(executando)
                registro = executando
            }
        } catch (e: Exception) {
            val executando = registro ?: throw e
            if (e is CreditException) {
                // o SAP guardou um rascunho: a excecao segue para quem avisa a autorizacao, e a repeticao nao pode criar outro
                guardar(executando.copy(codigo = RASCUNHO))
                throw e
            }
            if (nadaEnviado(e)) {
                guardar(executando.com(SituacaoOperacao.ERRO, e.message, emptyList()))
                throw SapIndisponivelException(e)
            }
            if (!recusada(e)) {
                logger.error("Retirada {} sem resultado conhecido", id.paraLog(), e)
                throw RetiradaIncertaException(e)
            }
            guardar(executando.com(SituacaoOperacao.ERRO, e.message, emptyList()))
            throw e
        }
        registro?.let { executando -> documento(resposta.body)?.let { (gerado, mensagem) ->
            guardar(executando.com(SituacaoOperacao.CONCLUIDO, mensagem, listOf(gerado)))
        } }
        return RetiradaCriada(resposta, true)
    }

    private fun reservar(id: String, chave: String, pedido: PedidoRetirada, usuario: User) {
        val conteudo = pedido.itensRetirada.map { "${it.LineId}|${it.itemCode}|${it.quantidade}" }.sorted() + (pedido.shipToCode ?: "")
        try {
            exigirChave(chave)
            store.reservarChave(id, pedido.docEntryVendaFutura, sha256Hex(conteudo.joinToString("\n")), usuario,
                "Esta confirmação já foi usada com outros itens; abra a retirada de novo")
        } catch (e: IllegalArgumentException) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, e.message, e)
        } catch (e: IllegalStateException) {
            throw ResponseStatusException(HttpStatus.CONFLICT, e.message, e)
        }
    }

    private fun resposta(operacao: OperacaoVendaFutura): ResponseEntity<Any> {
        val gerado = operacao.documentos.single()
        return if (gerado.tipo == AUTORIZACAO)
            ResponseEntity.accepted().body(AutorizacaoPendenteDto(gerado.docEntry.takeIf { it > 0 }, operacao.mensagem.orEmpty()))
        else ResponseEntity.ok(cotacoes.getById(gerado.docEntry).tryGetValue<Document>())
    }

    private fun documento(corpo: Any?): Pair<DocumentoGerado, String?>? = when (corpo) {
        is Document -> corpo.docEntry?.let { DocumentoGerado(COTACAO, it, corpo.docNum?.toIntOrNull()) to null }
        is AutorizacaoPendenteDto -> DocumentoGerado(AUTORIZACAO, corpo.autorizacaoId ?: 0) to corpo.motivo
        else -> null
    }

    /** Nulo = a tentativa anterior nao gravou e o pedido pode rodar. Sem certeza, [RetiradaIncertaException]. */
    private fun encontrar(anterior: OperacaoVendaFutura, pedido: PedidoRetirada): OperacaoVendaFutura? {
        fun antes(tipo: String) = anterior.documentos.single { it.tipo == tipo }.docEntry
        val pedidas = quantidades(pedido.itensRetirada.map { it.itemCode to BigDecimal.valueOf(it.quantidade) })
        val criada = odbc.consultar(SqlResource.carregar("odbc/retiradas-depois.sql"),
            mapOf("contrato" to pedido.docEntryVendaFutura, "cotacao" to antes(COTACAO)), 1000).rows
            .groupBy { inteiro(it["DocEntry"]) }
            .entries.firstOrNull { (_, linhas) ->
                mesmas(quantidades(linhas.map { it["Item"].toString() to it["Quantidade"].toString().toBigDecimal() }), pedidas)
            }?.key
        if (criada != null)
            return anterior.com(SituacaoOperacao.CONCLUIDO, null, listOf(DocumentoGerado(COTACAO, criada))).also(::guardar)
        val gravando = OffsetDateTime.parse(anterior.atualizadaEm).plus(carencia).isAfter(OffsetDateTime.now())
        // autorizacao nova pode ser desta retirada: o contrato dela so existe dentro do documento retido
        if (gravando || anterior.codigo == RASCUNHO || base().single { it.tipo == AUTORIZACAO }.docEntry > antes(AUTORIZACAO)) throw RetiradaIncertaException()
        return null
    }

    private fun quantidades(itens: List<Pair<String, BigDecimal>>): Map<String, BigDecimal> = itens.groupBy({ it.first }, { it.second })
        .mapValues { (_, q) -> q.fold(BigDecimal.ZERO, BigDecimal::add) }

    /** O SAP arredonda as casas da quantidade. */
    private fun mesmas(a: Map<String, BigDecimal>, b: Map<String, BigDecimal>) =
        a.keys == b.keys && a.all { (item, q) -> (q - b.getValue(item)).abs() < FOLGA }

    private fun base(): List<DocumentoGerado> {
        val linha = odbc.consultar(SqlResource.carregar("odbc/retirada-base.sql"), emptyMap(), 1).rows.single()
        return listOf(DocumentoGerado(COTACAO, inteiro(linha["Cotacao"])), DocumentoGerado(AUTORIZACAO, inteiro(linha["Autorizacao"])))
    }

    private fun inteiro(valor: Any?): Int = requireNotNull(valor) { "Consulta de retirada sem valor" }.toString().toBigDecimal().intValueExact()

    /** O SAP respondeu que nao gravou. */
    private fun recusada(e: Exception): Boolean = e is SapGenericException || e is HttpClientErrorException

    /** A cotacao ja teve o seu resultado: falha aqui so faz a repeticao procura-la no SAP. */
    private fun guardar(operacao: OperacaoVendaFutura) {
        try { store.salvar(operacao) } catch (e: Exception) { logger.error("Resultado da retirada {} nao registrado", operacao.id.paraLog(), e) }
    }

    companion object {
        const val TIPO = "RETIRADA"
        private val FOLGA = BigDecimal("0.01")
        private const val COTACAO = "OQUT"
        private const val AUTORIZACAO = "AUTORIZACAO"
        /** Marca do registro: a cotacao ficou como rascunho no SAP, a espera de aprovacao de credito. */
        private const val RASCUNHO = "RASCUNHO"
    }
}
