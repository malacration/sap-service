package br.andrew.sap.services.comercial.correcao

import JournalEntry
import JournalEntryLines
import br.andrew.sap.model.authentication.IdentidadePortal
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.sap.comercial.InternalReconciliationOpenTransRow
import br.andrew.sap.model.sap.comercial.InternalReconciliations
import br.andrew.sap.model.sap.documents.Invoice
import br.andrew.sap.model.self.vendafutura.DocumentoEvento
import br.andrew.sap.model.self.vendafutura.TipoEventoContrato
import br.andrew.sap.model.transaction.TransactionCodeTypes
import br.andrew.sap.model.transaction.UpdateTransactionCode
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.BaixaSpreadVendaFuturaService
import br.andrew.sap.services.comercial.DevolucaoAdiantamentoService
import br.andrew.sap.services.comercial.RecusaNegocio
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.comercial.devolucao.ConciliacaoDevolucaoEntregaService
import br.andrew.sap.services.comercial.devolucao.validarNotaDaDevolucao
import br.andrew.sap.services.comercial.devolucao.v2.AcoesDevolucaoServiceLayer
import br.andrew.sap.services.comercial.devolucao.v2.ApropriacaoDevolucaoService
import br.andrew.sap.services.comercial.devolucao.v2.MarcasNotaDevolucao
import br.andrew.sap.services.comercial.operacao.AndamentoOperacao
import br.andrew.sap.services.comercial.operacao.DocumentoGerado
import br.andrew.sap.services.comercial.operacao.OperacaoIncertaException
import br.andrew.sap.services.comercial.operacao.OperacaoNaoGravadaException
import br.andrew.sap.services.comercial.operacao.ResultadoOperacao
import br.andrew.sap.services.documents.DownPaymentService
import br.andrew.sap.services.documents.InvoiceService
import br.andrew.sap.model.sap.documents.DownPayment
import br.andrew.sap.services.financeiro.InternalReconciliationsService
import br.andrew.sap.services.journal.JournalEntriesService
import br.andrew.sap.services.rastreio.EventoContratoService
import br.andrew.sap.services.rastreio.CarimboPortal
import br.andrew.sap.services.rastreio.HistoricoContratoService
import br.andrew.sap.services.security.liberacao.Solicitante
import br.andrew.sap.model.sap.documents.base.adiantamento.ApropriacaoAdiantamento
import br.andrew.sap.model.sap.documents.base.adiantamento.DownPaymentsToDraw
import br.andrew.sap.model.self.vendafutura.Contrato
import br.andrew.sap.model.self.vendafutura.Status
import br.andrew.sap.services.batch.BatchId
import br.andrew.sap.services.comercial.ApropriacaoVendaFuturaService
import br.andrew.sap.services.comercial.ContratoVendaFuturaService
import br.andrew.sap.services.comercial.StatusContratoVendaFuturaService
import br.andrew.sap.services.documents.CreditNotesService
import com.fasterxml.jackson.annotation.JsonProperty
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.web.client.HttpClientErrorException
import java.math.BigDecimal
import java.time.Duration

/**
 * "Correção de pendências": corrige as notas e adiantamentos da lista fixa ([CatalogoCorrecoes]) levantada em 2026-12-22, um
 * por vez e so por admin. Nada varre o banco: o que nao esta na lista nao pode ser corrigido por aqui.
 *
 * Aplicar, dentro da trava do contrato: le o SAP de novo; qualquer diferenca do esperado recusa sem gravar; depois UM changeset
 * (atomico) com os lancamentos de hoje e a linha do historico, cujo Code e fixo por correcao. Essa linha e a prova de que os
 * lancamentos entraram: a nova tentativa a encontra e so conclui (conciliacoes e reapropriacao, idempotentes pelos saldos em
 * aberto), e duas execucoes ao mesmo tempo nao gravam duas vezes, porque o SAP recusa o Code repetido e desfaz o lote.
 *
 * As classes de centavos com caminho proprio (baixa com spread e devolucao de adiantamento) usam os servicos existentes, que
 * ja tomam a trava, revalidam e sao idempotentes.
 */
@Service
class CorrecaoPendenciaService(
    private val catalogo: CatalogoCorrecoes,
    private val consulta: CorrecaoPendenciaConsulta,
    private val trava: TravaContratoVendaFutura,
    private val batch: BatchService,
    private val invoices: InvoiceService,
    private val adiantamentos: DownPaymentService,
    private val lancamentos: JournalEntriesService,
    private val reconciliacoes: InternalReconciliationsService,
    private val acoes: AcoesDevolucaoServiceLayer,
    private val conciliacaoEntrega: ConciliacaoDevolucaoEntregaService,
    private val apropriacaoDevolucao: ApropriacaoDevolucaoService,
    private val baixaSpread: BaixaSpreadVendaFuturaService,
    private val devolucaoAdiantamento: DevolucaoAdiantamentoService,
    private val eventos: EventoContratoService,
    private val historico: HistoricoContratoService,
    private val apropriacao: ApropriacaoVendaFuturaService,
    private val status: StatusContratoVendaFuturaService,
    private val contratos: ContratoVendaFuturaService,
    private val devolucoes: CreditNotesService,
    @Value("\${venda-futura.conta-perda-spread:}") private val contaPerda: String,
    @Value("\${venda-futura.correcao-pendencias.habilitada:false}") private val habilitada: Boolean,
    // o gateway de leitura nao mostra o texto da procedure: quem instala o sap-sql confirma aqui
    @Value("\${venda-futura.correcao-pendencias.tn7-saldo-liquido:false}") private val tn7Liquida: Boolean,
) {
    private val logger = LoggerFactory.getLogger(CorrecaoPendenciaService::class.java)
    internal var prazoConclusoes: Duration = Duration.ofMinutes(1)

    fun contrato(id: String): Int = item(id).contrato

    private fun item(id: String) = catalogo.buscar(id) ?: throw IllegalArgumentException("A correção $id não está na lista")

    fun previa(): PreviaCorrecoes {
        val itens = catalogo.itens
        val periodo = consulta.periodo()
        val marcas = try { consulta.marcas(itens) } catch (e: Exception) {
            logger.warn("Correcao de pendencias: historico do contrato indisponivel", e)
            null
        }
        val fotos = consulta.fotos(itens, marcas.orEmpty())
        val impedimento = when {
            marcas == null -> "O histórico do contrato (@AR_CF_EVENTO) não está disponível nesta empresa; sem ele a correção não pode ser aplicada."
            !periodo.aberto -> "O período contábil de hoje (${periodo.data}) não está aberto para lançamentos."
            else -> null
        }
        val bloqueados = consulta.mesesBloqueados(itens.flatMap(::trocasDeCodigo))
        val naoComecar = if (!habilitada) "a correção de pendências está desligada neste ambiente"
            else if (impedimento != null) "a correção não pode ser aplicada agora" else null
        val linhas = itens.map { itemPrevia(it, fotos.getValue(it.id), marcas?.get(it.id) ?: MarcaCorrecao(false, emptyList()), bloqueados, naoComecar) }
        if (marcas != null) itens.zip(linhas).forEach { (item, linha) -> registrarSeTerminou(item, linha.situacao, marcas.getValue(item.id)) }
        val aplicadas = linhas.filter { it.situacao == SituacaoCorrecao.APLICADA }.map { it.id }.toSet()
        return PreviaCorrecoes(habilitada, periodo.data, impedimento, itens.zip(linhas) { item, linha ->
            val faltam = item.depoisDe - aplicadas
            if (linha.situacao == SituacaoCorrecao.PRONTA && faltam.isNotEmpty())
                linha.copy(situacao = SituacaoCorrecao.AGUARDANDO, aguarda = faltam) else linha
        })
    }

    /**
     * A marca CORRECAO-<id> entra com os lancamentos, antes das conciliacoes: nas correcoes em lote, sozinha, nao prova que
     * terminou. Sem a linha de conclusao (aplicada antes de ela existir, ou historico que falhou) vale o SAP de agora, e a
     * linha e gravada aqui para o movimento normal do contrato nao mudar a resposta depois.
     *
     * Situacao do contrato, baixa com spread e devolucao de adiantamento tambem terminam fora da tela (ConcluiContratosSchedule,
     * "Pendentes de Baixa", "Devolver adiantamento"): o SAP no estado final basta, e a conclusao entra no historico.
     *
     * So e CONCLUIDA o que o historico prova: a conclusao que falta e gravada na hora e lida de volta. Sem isso o contrato era
     * liberado so na memoria e, depois de reiniciar, o movimento normal dele o prenderia de novo.
     */
    fun andamento(itens: List<CorrecaoPendencia>): Map<String, AndamentoCorrecao> {
        val (marcas, lido) = ler(itens)
        val semProva = itens.filter { lido[it.id] == AndamentoCorrecao.SEM_REGISTRO }
        // com o SAP lento, o que nao couber no prazo fica pendente ate a proxima leitura
        val inicio = System.nanoTime()
        for (item in semProva) {
            registrarSeTerminou(item, SituacaoCorrecao.APLICADA, marcas.getValue(item.id), naHora = true)
            if (System.nanoTime() - inicio >= prazoConclusoes.toNanos()) break
        }
        val relidas = consulta.marcas(semProva)
        return lido + semProva.associate {
            it.id to if (provada(it, relidas.getValue(it.id))) AndamentoCorrecao.CONCLUIDA else AndamentoCorrecao.PENDENTE
        }
    }

    /** O mesmo que [andamento], sem gravar a conclusao que falta ([AndamentoCorrecao.SEM_REGISTRO]): cabe no tempo de uma requisicao. */
    fun andamentoSemGravar(itens: List<CorrecaoPendencia>): Map<String, AndamentoCorrecao> = ler(itens).second

    private fun ler(itens: List<CorrecaoPendencia>): Pair<Map<String, MarcaCorrecao>, Map<String, AndamentoCorrecao>> {
        val marcas = consulta.marcas(itens)
        val fotos = consulta.fotos(itens.filterNot { provada(it, marcas.getValue(it.id)) }, marcas)
        return marcas to itens.associate { item ->
            val marca = marcas.getValue(item.id)
            item.id to if (provada(item, marca)) AndamentoCorrecao.CONCLUIDA else when (situacao(item, fotos.getValue(item.id), marca)) {
                SituacaoCorrecao.APLICADA -> AndamentoCorrecao.SEM_REGISTRO
                SituacaoCorrecao.DIVERGENTE -> if (item.classe in SO_COMPLETA_A_MAO &&
                    faltas(item, fotos.getValue(item.id), marca).isNotEmpty()) AndamentoCorrecao.PENDENTE else AndamentoCorrecao.SEM_MARCA
                else -> AndamentoCorrecao.PENDENTE
            }
        }
    }

    /** O historico ja prova que terminou: nao depende do SAP de agora. */
    private fun provada(item: CorrecaoPendencia, marca: MarcaCorrecao) = marca.concluida || (marca.gravada && semChangeset(item))

    /** Terminada no SAP e sem prova no historico: grava a conclusao (Code fixo, entra uma vez). So le o SAP, nao lanca nada nele. */
    private fun registrarSeTerminou(item: CorrecaoPendencia, situacao: SituacaoCorrecao, marca: MarcaCorrecao, naHora: Boolean = false) {
        if (situacao != SituacaoCorrecao.APLICADA || provada(item, marca)) return
        if (marca.gravada) registrarConclusao(item, naHora = naHora)
        // quem abriu a tela nao e quem corrigiu: o autor fica Sistema
        else registrarConclusao(item, "já estava resolvida no SAP, sem usar a tela", HistoricoContratoService.SISTEMA, naHora)
    }

    private fun registrarConclusao(item: CorrecaoPendencia, como: String = "concluída", autor: IdentidadePortal? = null, naHora: Boolean = false) =
        historico.registrar(item.contrato, TipoEventoContrato.CORRECAO_APLICADA, documento(item), item.valor,
            "Correção de pendência ${item.id} $como", autor = autor, chave = item.chaveConclusao, naHora = naHora)

    fun concluida(id: String): Boolean {
        val item = item(id)
        val marca = consulta.marcas(listOf(item)).getValue(id)
        val situacao = situacao(item, consulta.fotos(listOf(item), mapOf(id to marca)).getValue(id), marca)
        registrarSeTerminou(item, situacao, marca)
        return situacao == SituacaoCorrecao.APLICADA
    }

    private fun trocasDeCodigo(item: CorrecaoPendencia): List<Int> = runCatching { PlanejadorCorrecao.planejar(item) }.getOrNull()
        ?.operacoes.orEmpty().filterIsInstance<OperacaoCorrecao.MudarCodigo>().map { it.transId }

    private fun itemPrevia(item: CorrecaoPendencia, foto: Foto, marca: MarcaCorrecao, bloqueados: Set<Int>,
                           naoComecar: String?): ItemPreviaCorrecao {
        val plano = runCatching { PlanejadorCorrecao.planejar(item).semCodigoDe(bloqueados) }
        val situacao = if (plano.isFailure) SituacaoCorrecao.DIVERGENTE else situacao(item, foto, marca)
        val divergencias = when {
            plano.isFailure -> listOf(plano.exceptionOrNull()?.message ?: "Receita inválida")
            situacao == SituacaoCorrecao.DIVERGENTE -> divergencias(item, foto)
            situacao == SituacaoCorrecao.INCOMPLETA -> faltas(item, foto, marca)
            else -> emptyList()
        }
        val principal = principal(item)
        // a etapa manual so vale no dia: nao pedir enquanto a correcao nao puder ser aplicada em seguida
        val passo = foto.passoCliente?.takeIf { situacao == SituacaoCorrecao.AGUARDANDO }
        val esperar = passo?.let { naoComecar ?: it.impedeHoje }
        val etapa = if (esperar != null) listOf("Não começar ainda a etapa manual no SAP: $esperar") else passo?.instrucoes.orEmpty()
        return ItemPreviaCorrecao(item.id, item.classe, item.classe.titulo, item.contrato,
            principal?.let { (if (it.nota) "NF " else "Adiantamento ") + it.docNum } ?: "Contrato ${item.contrato}", item.valor, situacao,
            etapa + plano.getOrNull()?.passos.orEmpty(),
            divergencias,
            listOfNotNull(item.observacao, plano.getOrNull()?.takeIf { faltaTn7(it) && !marca.gravada }?.let { AVISO_TN7 })
                .joinToString(" ").ifEmpty { null },
            if (passo == null) emptyList() else listOf(if (esperar == null) "a etapa manual no SAP, descrita no começo dos passos"
                else "a etapa manual no SAP, que ainda não pode ser feita"))
    }

    private fun situacao(item: CorrecaoPendencia, foto: Foto, marca: MarcaCorrecao): SituacaoCorrecao = when {
        // depois de concluida, o movimento normal do contrato (nova entrega, outra devolucao) nao reabre a correcao
        marca.concluida || (marca.gravada && semChangeset(item)) -> SituacaoCorrecao.APLICADA
        marca.gravada -> if (faltas(item, foto, marca).isEmpty()) SituacaoCorrecao.APLICADA else SituacaoCorrecao.INCOMPLETA
        item.classe == ClasseCorrecao.APROPRIACAO_NOTA_ERRADA -> when {
            foto.passoCliente == null -> SituacaoCorrecao.DIVERGENTE
            item.esperado.diferencas(foto).isEmpty() -> SituacaoCorrecao.AGUARDANDO
            etapaClienteFeita(item, foto) && foto.passoCliente.impedimentos.isEmpty() -> SituacaoCorrecao.PRONTA
            else -> SituacaoCorrecao.DIVERGENTE
        }
        item.esperado.diferencas(foto).isEmpty() -> SituacaoCorrecao.PRONTA
        // sem marca: os servicos existentes sao idempotentes sozinhos; terminado (por aqui ou pela rotina) = nada a fazer
        semChangeset(item) && faltas(item, foto, marca).isEmpty() -> SituacaoCorrecao.APLICADA
        baixaInterrompida(item, foto) -> SituacaoCorrecao.INCOMPLETA
        else -> SituacaoCorrecao.DIVERGENTE
    }

    /** Os saldos sao os que o cancelamento no cliente SAP deixa; a data dele e conferida a parte ([PassoCliente.impedimentos]). */
    private fun etapaClienteFeita(item: CorrecaoPendencia, foto: Foto) = item.classe == ClasseCorrecao.APROPRIACAO_NOTA_ERRADA &&
        PlanejadorCorrecao.depoisDoCliente(item).diferencas(foto).isEmpty()

    private fun divergencias(item: CorrecaoPendencia, foto: Foto): List<String> {
        if (item.classe != ClasseCorrecao.APROPRIACAO_NOTA_ERRADA) return item.esperado.diferencas(foto)
        val passo = foto.passoCliente ?: return listOf("Não foi possível conferir a etapa no cliente SAP")
        // cancelada no cliente: o que interessa e o que difere do estado que o cancelamento deixa
        if (foto.conciliacoes.any { it.numero == passo.conciliacao }) return item.esperado.diferencas(foto)
        return PlanejadorCorrecao.depoisDoCliente(item).diferencas(foto) + passo.impedimentos
    }

    private fun semChangeset(item: CorrecaoPendencia) =
        PlanejadorCorrecao.planejar(item).conclusao in setOf(Conclusao.BAIXAR_COM_SPREAD, Conclusao.DEVOLVER_ADIANTAMENTO,
            Conclusao.REVISAR_STATUS)

    private fun faltaTn7(plano: PlanoCorrecao) = plano.exigeTn7Liquida && !tn7Liquida

    /**
     * A baixa com spread grava a perda e a apropriacao num lote e concilia em outro. Parou entre os dois: o SAP esta como o
     * esperado mais uma unica apropriacao, menor que a nota em no maximo o spread da lista. Repetir a baixa so concilia.
     */
    private fun baixaInterrompida(item: CorrecaoPendencia, foto: Foto): Boolean {
        if (item.classe != ClasseCorrecao.AJUSTE_SPREAD) return false
        val apropriacao = foto.documentos("APROPRIACAO").singleOrNull() ?: return false
        val saques = foto.documentos("SAQUE").filter { it.transId == apropriacao.docEntry }
        val diferenca = item.esperado.documentos("NOTA").single().valor - apropriacao.valor
        val partidas = foto.partidas.filter { it.transId != apropriacao.transId }
        val conciliadas = partidas.flatMap { it.conciliacoes }.toSet()
        val resto = foto.copy(documentos = foto.documentos - apropriacao - saques.toSet(), partidas = partidas,
            conciliacoes = foto.conciliacoes.filter { it.numero in conciliadas })
        return diferenca.signum() >= 0 && diferenca <= item.valor && saques.map { it.valor }.total().igual(apropriacao.valor) &&
            item.esperado.diferencas(resto).isEmpty()
    }

    /** O que ainda falta para o estado final da correcao. Vazio = pronta. */
    internal fun faltas(item: CorrecaoPendencia, foto: Foto, marca: MarcaCorrecao): List<String> {
        val esperado = item.esperado
        fun abertas(vararg tipos: String) = (esperado.documentos(*tipos) + foto.documentos(*tipos)).map { it.transId }.toSet()
            .plus(marca.lancamentos).flatMap { foto.partidas(it) }.filter { it.aberta }
        fun texto(partidas: List<PartidaFoto>) = partidas.map { "Lançamento ${it.transId}/${it.linha} ainda em aberto na conta ${it.conta}" }
        val ativas = foto.documentos("APROPRIACAO")
        return when (item.classe) {
            ClasseCorrecao.DEVOLUCAO_APROPRIADA, ClasseCorrecao.DEVOLUCAO_SEM_APROPRIACAO -> {
                val fica = esperado.documentos("NOTA").single().valor - item.valor
                val antiga = esperado.documentos("APROPRIACAO").map { it.docEntry }
                val apropriado = ativas.filter { it.docEntry !in antiga }.map { it.valor }.total()
                texto(abertas("NOTA", "VFET", "VFEC", "VFDV")) +
                    ativas.filter { it.docEntry in antiga }.map { "A apropriação ${it.docNum} continua ativa" } +
                    if (apropriado < fica.dinheiro()) listOf("Saldo de ${(fica - apropriado).reais()} da nota sem apropriação") else emptyList()
            }
            ClasseCorrecao.RECREDITO_SEM_CONCILIACAO -> texto(abertas("VFEC", "VFDV", "AROU"))
            ClasseCorrecao.APROPRIACAO_DUPLICADA -> texto(abertas("VFEC")) +
                ativas.filter { it.docEntry != item.manter }.map { "A apropriação ${it.docNum} continua ativa" }
            ClasseCorrecao.AJUSTE_SPREAD -> texto(abertas("VFET", "VFEC")) +
                if (ativas.isEmpty()) listOf("A nota ainda não foi apropriada")
                else if (ativas.size == 1 && foto.documentos("VFEC").size == 1) emptyList()
                else listOf("A apropriação ${ativas.joinToString { it.docNum.orEmpty() }} ainda não foi conciliada com a reclassificação")
            ClasseCorrecao.ADIANTAMENTO_PAGO_A_MENOR -> texto(abertas("ODPI").filter { it.parceiro })
            ClasseCorrecao.ADIANTAMENTO_CENTAVOS_NAO_PAGO -> foto.documentos("ODPI").map { "O adiantamento ${it.docNum} ainda não foi devolvido" }
            ClasseCorrecao.ENTREGA_SEM_APROPRIACAO -> texto(abertas("VFET", "VFEC")) +
                if (ativas.size == 1) emptyList() else listOf("A nota tem ${ativas.size} apropriações ativas")
            ClasseCorrecao.DEVOLUCAO_AVULSA -> texto(abertas("NOTA", "VFET", "VFEC", "VFDV"))
            ClasseCorrecao.DEVOLUCAO_SEM_RECLASSIFICACAO ->
                foto.documentos("ORIN").filter { it.marca == "1" }.map { "A devolução ${it.docNum} continua na fila da rotina" }
            // sem reclassificacao ativa (ja estornada), basta a apropriacao sair e a linha dela fechar
            ClasseCorrecao.ENTREGA_CANCELADA_APROPRIADA -> texto(abertas("VFEC", "APROPRIACAO")) +
                ativas.map { "A apropriação ${it.docNum} continua ativa" } +
                foto.documentos("VFEC").map { "A reclassificação ${it.transId} continua com o código VFEC" }
            ClasseCorrecao.ENTREGA_CANCELADA_RECLASSIFICADA -> texto(abertas("VFET"))
            ClasseCorrecao.APROPRIACAO_NOTA_ERRADA -> {
                val e = PlanejadorCorrecao.lerNotaErrada(item)
                val outras = esperado.documentos("APROPRIACAO") - e.apropriacao
                val novas = ativas.filter { a -> a.docEntry != e.apropriacao.docEntry && outras.none { it.docEntry == a.docEntry } }
                val sacado = foto.documentos("SAQUE").filter { s -> s.docEntry == e.saque.docEntry && novas.any { it.docEntry == s.transId } }.map { it.valor }.total()
                val passo = foto.passoCliente
                texto((listOf(e.vfet, e.apropriacao.transId) + novas.map { it.transId }).flatMap { foto.partidas(it) }.filter { it.aberta }) +
                    ativas.filter { it.docEntry == e.apropriacao.docEntry }.map { "A apropriação ${it.docNum} continua ativa" } +
                    outras.filter { o -> ativas.none { it.docEntry == o.docEntry } }.map { "A apropriação ${it.docNum}, que devia ficar, não está mais ativa" } +
                    (if (novas.size == 1 && novas.single().valor.igual(e.nota.valor) && sacado.igual(e.nota.valor)) emptyList()
                    else listOf("A NF ${e.nota.docNum} devia ter uma apropriação só, de ${e.nota.valor.reais()} do adiantamento ${e.saque.docNum}")) +
                    if (passo != null && passo.lancamentos.size == 3 && passo.efeito.keys.all { it in e.contas } && passo.efeito.values.all { it.signum() == 0 }) emptyList()
                    else listOf("Os três lançamentos (estorno, cancelamento e apropriação nova) não se anulam em cada conta; confira no SAP")
            }
            // a rotina pode ja ter avancado o contrato entregue para concluido
            ClasseCorrecao.STATUS_CONTRATO -> if (foto.statusContrato == item.statusNovo ||
                (item.statusNovo == "entregue" && foto.statusContrato == "concluido")) emptyList()
                else listOf("Situação do contrato ainda é ${foto.statusContrato}")
        }
    }

    /** Corpo do job (ExecutorOperacoesVendaFutura). */
    fun aplicar(id: String, usuario: User): ResultadoOperacao {
        check(habilitada) { "A correção de pendências está desligada neste ambiente (venda-futura.correcao-pendencias.habilitada)" }
        val item = item(id)
        val plano = PlanejadorCorrecao.planejar(item)
        logger.info("Correcao de pendencia {} (contrato {}) pedida por {}", id, item.contrato, usuario.id)
        return if (semChangeset(item)) aplicarServico(item, plano, usuario)
        else trava.executar(item.contrato) { contrato ->
            trava.executarAdiantamentos(item.esperado.documentos("SAQUE", "ODPI").map { it.docEntry }.distinct()) { adiantamento ->
                aplicarSobTrava(item, plano) { contrato(); adiantamento() }
            }
        }
    }

    private fun aplicarServico(item: CorrecaoPendencia, plano: PlanoCorrecao, usuario: User): ResultadoOperacao {
        val marca = consulta.marcas(listOf(item)).getValue(item.id)
        val foto = consulta.fotos(listOf(item)).getValue(item.id)
        when (situacao(item, foto, marca)) {
            SituacaoCorrecao.APLICADA -> {
                registrarSeTerminou(item, SituacaoCorrecao.APLICADA, marca)
                return ResultadoOperacao(emptyList(), listOf("Nada a fazer: a pendência já estava resolvida no SAP."))
            }
            SituacaoCorrecao.PRONTA -> exigirPeriodo()
            SituacaoCorrecao.INCOMPLETA -> exigirPeriodo("a correção continua incompleta")
            else -> recusar(item, foto)
        }
        val nome = usuario.name ?: usuario.userName
        val documentos = when (plano.conclusao) {
            Conclusao.BAIXAR_COM_SPREAD -> baixar(item, nome)
            Conclusao.DEVOLVER_ADIANTAMENTO ->
                devolucaoAdiantamento.executar(item.contrato, item.adiantamentos.single(), Solicitante(usuario.id, nome))
            else -> { revisarStatus(item); emptyList() }
        }
        return ResultadoOperacao(documentos, gravarMarca(item))
    }

    /** Aqui a marca e a unica prova de que foi a tela que corrigiu; sem ela o contrato nao volta para as rotinas, entao a falha aparece. */
    private fun gravarMarca(item: CorrecaoPendencia): List<String> = try {
        eventos.save(historico.montar(item.contrato, TipoEventoContrato.CORRECAO_APLICADA, documento(item), item.valor, detalhe(item),
            null, null, CarimboPortal.atual() ?: HistoricoContratoService.SISTEMA, item.chaveMarca))
        emptyList()
    } catch (e: Exception) {
        if (HistoricoContratoService.repetido((e as? HttpClientErrorException)?.responseBodyAsString ?: e.message)) emptyList()
        else {
            logger.error("Correcao de pendencia {}: aplicada, mas a marca {} nao foi gravada", item.id, item.codigoMarca, e)
            listOf("A correção terminou, mas o histórico não foi gravado: o contrato ${item.contrato} continua fora das rotinas automáticas. Avise o suporte.")
        }
    }

    /**
     * spread = a diferenca da lista: se os adiantamentos mudaram e ela ficou maior, a baixa recusa. Na falha, o SAP e lido de
     * novo para dizer o que ficou gravado: a perda e a apropriacao entram antes da conciliacao.
     */
    private fun baixar(item: CorrecaoPendencia, usuario: String): List<DocumentoGerado> {
        try {
            val baixa = baixaSpread.baixarComSpread(item.notas.single(), item.valor, usuario)
            return listOfNotNull(baixa.DocEntryApropriado?.let { DocumentoGerado("APROPRIACAO", it, baixa.DocNumApropriado?.toIntOrNull()) },
                baixa.JdtNumAjuste?.let { DocumentoGerado("AROU", it, it) })
        } catch (e: Exception) {
            val foto = try { consulta.fotos(listOf(item)).getValue(item.id) } catch (leitura: Exception) { e.addSuppressed(leitura); null }
            when {
                foto == null -> throw incerta(e)
                faltas(item, foto, MarcaCorrecao(false, emptyList())).isEmpty() -> {
                    logger.warn("Correcao de pendencia {}: a baixa terminou no SAP, mas a resposta falhou", item.id, e)
                    return foto.documentos("APROPRIACAO").map { DocumentoGerado("APROPRIACAO", it.docEntry, it.docNum?.toIntOrNull()) }
                }
                baixaInterrompida(item, foto) -> throw CorrecaoIncompletaException(e, "O ajuste e a apropriação já foram gravados")
                item.esperado.diferencas(foto).isEmpty() && !AndamentoOperacao.respostaPerdida(e) -> throw e
                else -> throw incerta(e)
            }
        }
    }

    private fun incerta(e: Exception) = OperacaoIncertaException("Não foi possível confirmar no SAP o que foi gravado (${e.message}). " +
        "Consulte as pendências de novo antes de repetir; não lance à mão.", e)

    /**
     * Reabrir: a situacao que o servico de status calcula. Entregue: a mesma conta, numa consulta so e com
     * os itens que faltam (correcao-pendencias-entregas.sql). Se as entregas nao confirmarem, nada e gravado.
     */
    private fun revisarStatus(item: CorrecaoPendencia) = trava.executar(item.contrato) { verificar ->
        val motivo = "correção de pendência ${item.id}"
        if (item.statusNovo == Status.aberto.name) {
            status.reabrirSeEntregaDesfeita(item.contrato, motivo = motivo, verificar = verificar)
                ?: throw CorrecaoDivergenteException("As entregas do contrato ${item.contrato} fecham com o contratado; nada foi gravado")
        } else {
            val contrato = contratos.getById(item.contrato).tryGetValue<Contrato>()
            val pendentes = consulta.itensPendentes(item.contrato)
            if (contrato.U_status != Status.aberto || pendentes.isNotEmpty())
                throw CorrecaoDivergenteException("O contrato ${item.contrato} não está aberto com tudo entregue " +
                    "(itens pendentes: ${pendentes.joinToString().ifEmpty { "nenhum" }}); nada foi gravado")
            verificar()
            status.atualizar(item.contrato, Status.entregue, contrato.U_status, motivo = motivo)
        }
    }

    /** Adiantamentos que cobrem a nota sem diferenca. Conferido antes da marca: sem cobertura nada e gravado. */
    private fun saques(nota: Invoice, valor: BigDecimal): List<DownPaymentsToDraw> {
        val resultado = ApropriacaoAdiantamento(nota, adiantamentos.adiantamentosAbertos(nota), valorNecessario = valor).calcular()
        if (resultado.downPayments.isEmpty() || resultado.diferenca.signum() != 0)
            throw CorrecaoDivergenteException("Os adiantamentos do contrato não cobrem a NF ${nota.docNum}: faltam " +
                "${resultado.diferenca.reais()}")
        return resultado.downPayments
    }

    private fun apropriar(item: CorrecaoPendencia, verificar: () -> Unit): List<String> {
        val nota = invoices.getById(item.notas.single()).tryGetValue<Invoice>()
        val vfet = item.esperado.documentos("VFET", "VFEC").single().transId
        if (apropriacao.apropriacoesAtivas(nota).isEmpty()) {
            val saques = saques(nota, item.valor)
            verificar()
            apropriacao.conciliar(nota, lancamentos.getById(vfet).tryGetValue<JournalEntry>(), saques)
            return emptyList()
        }
        // a tentativa anterior caiu entre a apropriacao e a conciliacao: so concilia
        return apropriacaoDevolucao.fecharRedutora(nota, vfet, "correcao-pendencia:${item.id}", emptyList(), nota.docNum!!,
            { conciliacaoEntrega.reclassificacao(nota).codigo }, verificar).avisos
    }

    private fun aplicarSobTrava(item: CorrecaoPendencia, plano: PlanoCorrecao, verificar: () -> Unit): ResultadoOperacao {
        val anterior = consulta.marcas(listOf(item)).getValue(item.id)
        if (anterior.concluida) return ResultadoOperacao(emptyList(), listOf("Nada a fazer: a correção já foi concluída."))
        if (!anterior.gravada) {
            if (faltaTn7(plano)) throw OperacaoNaoGravadaException("Correção ${item.id}: nada foi gravado. $AVISO_TN7")
            val foto = consulta.fotos(listOf(item)).getValue(item.id)
            when (situacao(item, foto, anterior)) {
                SituacaoCorrecao.PRONTA -> Unit
                SituacaoCorrecao.AGUARDANDO -> {
                    exigirPeriodo()
                    val passo = foto.passoCliente!!
                    throw CorrecaoDivergenteException("Falta a etapa manual no SAP; nada foi gravado. " +
                        (passo.impedeHoje?.let { "Não começar hoje: $it" } ?: passo.instrucoes.joinToString("; ")))
                }
                else -> recusar(item, foto)
            }
            exigirAnteriores(item)
            if (plano.conclusao == Conclusao.APROPRIAR) saques(invoices.getById(item.notas.single()).tryGetValue<Invoice>(), item.valor)
            val possivel = try { plano.semCodigoDe(consulta.mesesBloqueados(trocasDeCodigo(item))) } catch (e: IllegalArgumentException) {
                throw CorrecaoDivergenteException("${e.message}; nada foi gravado")
            }
            val hoje = exigirPeriodo()
            // a etapa manual foi conferida com a data da foto: virou o dia, o lote sairia com outra
            foto.passoCliente?.let { if (it.hoje != hoje) throw CorrecaoDivergenteException("O dia virou no SAP durante a conferência; nada foi gravado. " +
                "Não refazer a etapa manual: avise o suporte") }
            val lote = montar(item, possivel, hoje)
            verificar()
            batch.run(lote)
            logger.info("Correcao de pendencia {} (contrato {}): lancamentos gravados", item.id, item.contrato)
        }
        try {
            val marca = consulta.marcas(listOf(item)).getValue(item.id)
            check(marca.gravada) { "O SAP aceitou o lote, mas a marca ${item.codigoMarca} não foi encontrada" }
            val avisos = concluir(item, plano, marca, verificar)
            val foto = consulta.fotos(listOf(item), mapOf(item.id to marca)).getValue(item.id)
            val faltas = faltas(item, foto, marca)
            check(faltas.isEmpty() || avisos.isNotEmpty()) { faltas.joinToString("; ") }
            if (faltas.isEmpty()) registrarConclusao(item)
            return ResultadoOperacao(gerados(item, foto, marca), avisos)
        } catch (e: Exception) {
            throw if (plano.conclusao == Conclusao.APROPRIAR) CorrecaoIncompletaException(e, apropriacaoFeita(item)) else CorrecaoIncompletaException(e)
        }
    }

    /** O lote desta classe so tem a linha do historico: a mensagem nao pode dizer que a nota ja foi apropriada sem conferir. */
    private fun apropriacaoFeita(item: CorrecaoPendencia): String = try {
        if (consulta.fotos(listOf(item)).getValue(item.id).documentos("APROPRIACAO").isEmpty())
            "A correção foi iniciada e a nota ainda não foi apropriada" else "A apropriação da nota já foi gravada"
    } catch (e: Exception) {
        logger.warn("Correcao de pendencia {}: apropriacao nao conferida depois da falha", item.id, e)
        "A correção foi iniciada e não foi possível conferir se a nota foi apropriada"
    }

    /** Sem as correcoes que liberam o adiantamento, a nota poderia consumir um saldo que ainda vai mudar. */
    private fun exigirAnteriores(item: CorrecaoPendencia) {
        if (item.depoisDe.isEmpty()) return
        val anteriores = item.depoisDe.map { item(it) }
        val marcas = consulta.marcas(anteriores)
        val fotos = consulta.fotos(anteriores, marcas)
        val faltam = anteriores.filter { situacao(it, fotos.getValue(it.id), marcas.getValue(it.id)) != SituacaoCorrecao.APLICADA }
        if (faltam.isNotEmpty())
            throw CorrecaoDivergenteException("Aplique antes ${faltam.joinToString(", ") { it.id }}, do mesmo contrato; nada foi gravado")
    }

    private fun recusar(item: CorrecaoPendencia, foto: Foto): Nothing = throw CorrecaoDivergenteException(
        (if (semChangeset(item)) "O SAP mudou desde o levantamento e esta tentativa não gravou nada. Confira o que mudou antes de lançar à mão. "
        else "O SAP mudou desde o levantamento e nada foi gravado. ") + divergencias(item, foto).joinToString("; "))

    private fun exigirPeriodo(consequencia: String = "nada foi gravado"): String = consulta.periodo().let {
        check(it.aberto) { "O período contábil de hoje (${it.data}) não está aberto para lançamentos; $consequencia" }
        it.data
    }

    private fun principal(item: CorrecaoPendencia) = if (item.classe == ClasseCorrecao.APROPRIACAO_NOTA_ERRADA) PlanejadorCorrecao.lerNotaErrada(item).nota
        else item.esperado.documentos.firstOrNull { it.nota || it.tipo == "ODPI" }

    private fun documento(item: CorrecaoPendencia) = principal(item)?.let { 
        DocumentoEvento(if (it.nota) "OINV" else "ODPI", it.docEntry, it.docNum?.toIntOrNull())
    }

    private fun detalhe(item: CorrecaoPendencia) = "Correção de pendência ${item.id}: ${item.classe.titulo}"

    private fun montar(item: CorrecaoPendencia, plano: PlanoCorrecao, hoje: String): BatchList {
        val nota = principal(item)?.takeIf { it.tipo != "ODPI" }?.let { invoices.getById(it.docEntry).tryGetValue<Invoice>() }
        val adiantamento = item.adiantamentos.singleOrNull()?.let { adiantamentos.getById(it).tryGetValue<DownPayment>() }
        val cliente = nota?.CardCode ?: adiantamento!!.CardCode
        val filial = (nota?.getBPL_IDAssignedToInvoice() ?: adiantamento!!.getBPL_IDAssignedToInvoice()).toIntOrNull()
            ?: throw IllegalStateException("Documento sem filial")
        check((nota?.U_venda_futura ?: adiantamento!!.U_venda_futura) == item.contrato) { "O documento não pertence ao contrato ${item.contrato}" }
        val lote = BatchList()
        plano.operacoes.forEach { op ->
            when (op) {
                is OperacaoCorrecao.MarcarNotaDevolvida -> lote.add(BatchMethod.PATCH, MarcasNotaDevolucao(op.docEntry), invoices)
                is OperacaoCorrecao.LiberarDevolucao -> lote.add(BatchMethod.PATCH, DevolucaoTratada(op.docEntry), devolucoes)
                is OperacaoCorrecao.VincularDevolucao -> {
                    val devolucao = devolucoes.getById(op.docEntry).tryGetValue<Invoice>()
                    try {
                        devolucao.validarNotaDaDevolucao(item.notas.single())
                    } catch (e: RuntimeException) {
                        if (e !is RecusaNegocio) throw e
                        throw CorrecaoDivergenteException("${e.message} Nada foi gravado.")
                    }
                    lote.add(BatchMethod.PATCH, DevolucaoVinculada(op.docEntry, op.contrato), devolucoes)
                }
                is OperacaoCorrecao.CancelarConciliacao ->
                    lote.add(BatchMethod.POST, AcoesDevolucaoServiceLayer.corpoCancelarConciliacao(op.numero), acoes.cancelarConciliacao)
                is OperacaoCorrecao.CancelarApropriacao ->
                    lote.add(BatchMethod.POST, AcoesDevolucaoServiceLayer.corpoCancelarNota(op.docEntry, hoje), acoes.cancelarNotaComData)
                is OperacaoCorrecao.Apropriar -> lote.add(BatchMethod.POST, apropriacao.montarApropriacao(nota!!, op.reclassificacao,
                    listOf(DownPaymentsToDraw().also { it.docEntry = op.adiantamento.docEntry; it.grossAmountToDraw = op.valor })).also {
                        it.docDate = hoje; it.DocDueDate = hoje
                    }, invoices)
                is OperacaoCorrecao.MudarCodigo ->
                    lote.add(BatchMethod.PATCH, UpdateTransactionCode(op.transId.toString(), TransactionCodeTypes.valueOf(op.codigo)), lancamentos)
                is OperacaoCorrecao.Lancar -> lote.add(BatchMethod.POST, lancamento(item, op, cliente, filial, hoje), lancamentos)
                is OperacaoCorrecao.Conciliar -> lote.add(BatchMethod.POST, conciliacao(op, cliente), reconciliacoes)
            }
        }
        val detalhe = if (plano.conclusao == Conclusao.APROPRIAR) "Correção de pendência ${item.id} iniciada: ${item.classe.titulo}" else detalhe(item)
        val evento = historico.montar(item.contrato, TipoEventoContrato.CORRECAO_APLICADA, documento(item), item.valor, detalhe,
            null, null, CarimboPortal.atual() ?: HistoricoContratoService.SISTEMA, item.chaveMarca)
        check(evento.Code == item.codigoMarca) { "Marca da correção fora do padrão: ${evento.Code}" }
        return lote.add(BatchMethod.POST, evento, eventos)
    }

    private fun lancamento(item: CorrecaoPendencia, op: OperacaoCorrecao.Lancar, cliente: String, filial: Int, hoje: String): JournalEntry {
        val resultado = op.linhas.any { it.conta == PlanejadorCorrecao.CONTA_PERDA }
        check(!resultado || contaPerda.isNotBlank()) { "venda-futura.conta-perda-spread não configurada" }
        return JournalEntry(op.linhas.map { l ->
            JournalEntryLines(if (l.conta == PlanejadorCorrecao.CONTA_PERDA) contaPerda else l.conta, l.debito.toDouble(), l.credito.toDouble(),
                filial, item.centroCusto.getOrNull(0).takeIf { resultado }, item.centroCusto.getOrNull(1).takeIf { resultado }).also {
                if (l.parceiro) it.ShortName = cliente
            }
        }, op.memo).also {
            it.TransactionCode = op.codigo
            it.Reference = op.referencia
            it.Reference2 = item.codigoMarca
            it.ReferenceDate = hoje
            it.taxDate = hoje
            it.DueDate = hoje
        }
    }

    private fun conciliacao(op: OperacaoCorrecao.Conciliar, cliente: String) = InternalReconciliations().also { r ->
        r.cardOrAccount = if (op.porConta) "coaAccount" else "coaCard"
        fun linha(p: PartidaFoto, debito: Boolean) = InternalReconciliationOpenTransRow().also {
            it.creditOrDebit = if (debito) "codDebit" else "codCredit"
            it.transId = p.transId
            it.transRowId = p.linha
            it.reconcileAmount = (if (debito) p.abertoDebito else p.abertoCredito).toDouble()
            it.shortName = if (op.porConta) p.conta else cliente
        }
        r.internalReconciliationOpenTransRows = op.creditos.map { linha(it, false) } + op.debitos.map { linha(it, true) }
    }

    /** Passos que dependem dos lancamentos novos. Devolve os avisos. */
    private fun concluir(item: CorrecaoPendencia, plano: PlanoCorrecao, marca: MarcaCorrecao, verificar: () -> Unit): List<String> {
        verificar()
        return when (plano.conclusao) {
            Conclusao.FECHAR_DEVOLUCAO -> fecharDevolucao(item, verificar)
            Conclusao.APROPRIAR -> apropriar(item, verificar)
            Conclusao.CONCILIAR_APROPRIACAO -> conciliarApropriacao(item, verificar)
            Conclusao.CONCILIAR_ESTORNO -> { conciliarEstorno(item, marca); emptyList() }
            else -> emptyList()
        }
    }

    /** So concilia, e so se a apropriacao do lote existe: sem ela, o fechamento da redutora faria outra. Repetir nao grava de novo. */
    private fun conciliarApropriacao(item: CorrecaoPendencia, verificar: () -> Unit): List<String> {
        val e = PlanejadorCorrecao.lerNotaErrada(item)
        val nota = invoices.getById(e.nota.docEntry).tryGetValue<Invoice>()
        val ativas = apropriacao.apropriacoesAtivas(nota)
        check(ativas.size == 1) { "A NF ${e.nota.docNum} devia ter uma apropriação e tem ${ativas.size}" }
        return apropriacaoDevolucao.fecharRedutora(nota, e.vfet, "correcao-pendencia:${item.id}", emptyList(), nota.docNum!!,
            { conciliacaoEntrega.reclassificacao(nota).codigo }, verificar).avisos
    }

    /** Mesmos passos j e k da devolucao pelo portal. */
    private fun fecharDevolucao(item: CorrecaoPendencia, verificar: () -> Unit): List<String> {
        val nota = invoices.getById(item.notas.single()).tryGetValue<Invoice>()
        val reclassificacao = conciliacaoEntrega.reclassificacao(nota)
        conciliacaoEntrega.conciliar(nota.docEntry!!, reclassificacao.transId)
        verificar()
        return apropriacaoDevolucao.fecharRedutora(nota, reclassificacao.transId, "correcao-pendencia:${item.id}",
            item.esperado.documentos("SAQUE").map { it.docEntry }.distinct(), item.esperado.documentos("ORIN").maxBy { it.docEntry }.docNum!!,
            { conciliacaoEntrega.reclassificacao(nota).codigo }, verificar).avisos
    }

    /**
     * Concilia, conta a conta, o estorno desta correcao com as linhas do documento original que ainda estao em aberto. A
     * reclassificacao de NF cancelada sai de VFEC no mesmo lote: o estorno tem data de hoje e nao preenche StornoToTr, entao com o
     * codigo antigo ela continuaria contando como ativa. AROU e o codigo do estorno. Em mes bloqueado o SAP nao deixa trocar, e a
     * consulta ja a devolve como VFET (sem apropriacao ativa): a correcao termina e so o rotulo no SAP continua VFEC.
     */
    private fun conciliarEstorno(item: CorrecaoPendencia, marca: MarcaCorrecao) {
        val estorno = marca.lancamentos.singleOrNull() ?: throw IllegalStateException("Estorno da correção não encontrado")
        val foto = consulta.fotos(listOf(item), mapOf(item.id to marca)).getValue(item.id)
        val originais = item.esperado.documentos("VFET", "VFEC", "ODPI").flatMap { foto.partidas(it.transId) }.filter { it.parceiro && it.aberta }
        val cliente by lazy {
            item.notas.singleOrNull()?.let { invoices.getById(it).tryGetValue<Invoice>().CardCode }
                ?: adiantamentos.getById(item.adiantamentos.single()).tryGetValue<DownPayment>().CardCode
        }
        val lote = BatchList()
        foto.partidas(estorno).filter { it.parceiro && it.aberta }.forEach { linha ->
            val original = originais.singleOrNull { it.conta == linha.conta && it.abertoDebito.igual(linha.abertoCredito) &&
                it.abertoCredito.igual(linha.abertoDebito) }
                ?: throw IllegalStateException("Não há uma linha única em aberto para conciliar com o estorno ${linha.transId}/${linha.linha}")
            val (debito, credito) = if (linha.abertoDebito.signum() > 0) linha to original else original to linha
            lote.add(BatchMethod.POST, conciliacao(OperacaoCorrecao.Conciliar(false, listOf(debito), listOf(credito)), cliente), reconciliacoes)
        }
        if (item.classe == ClasseCorrecao.ENTREGA_CANCELADA_APROPRIADA) {
            foto.documentos("VFEC").forEach { lote.add(BatchMethod.PATCH, UpdateTransactionCode(it.transId.toString(), TransactionCodeTypes.AROU), lancamentos) }
        }
        if (lote.isNotEmpty()) batch.run(lote)
    }

    private fun gerados(item: CorrecaoPendencia, foto: Foto, marca: MarcaCorrecao): List<DocumentoGerado> {
        val antigas = item.esperado.documentos("APROPRIACAO")
        val ativas = foto.documentos("APROPRIACAO")
        return antigas.filter { a -> ativas.none { it.docEntry == a.docEntry } }
            .map { DocumentoGerado("APROPRIACAO_CANCELADA", it.docEntry, it.docNum?.toIntOrNull()) } +
            marca.lancamentos.map { DocumentoGerado("LANCAMENTO", it, it) } +
            ativas.filter { a -> antigas.none { it.docEntry == a.docEntry } }
                .map { DocumentoGerado("APROPRIACAO", it.docEntry, it.docNum?.toIntOrNull()) }
    }

    private companion object {
        /**
         * So o estado final e correcao feita a mao, que um admin possa aceitar. Pela metade, a nota errada (contrato 22) deixaria
         * a certa sem apropriacao, e a devolucao avulsa (414), que nao marca a nota nem tem base nela, seria apropriada pela
         * rotina como entrega normal. Nas outras classes ha mais de um jeito valido de resolver, e exigir este prenderia o contrato.
         */
        val SO_COMPLETA_A_MAO = setOf(ClasseCorrecao.APROPRIACAO_NOTA_ERRADA, ClasseCorrecao.DEVOLUCAO_AVULSA)

        const val AVISO_TN7 = "Exige o deploy do sap-sql: a TN 7 antiga recusa apropriar o que ficou de uma nota com devolução. Depois de " +
            "instalar a nova, ligue venda-futura.correcao-pendencias.tn7-saldo-liquido."
    }
}

/** PATCH da devolucao: a rotina de estorno deixa de tentar esta devolucao. */
internal class DevolucaoTratada(private val docEntry: Int) : BatchId {
    @get:JsonProperty("U_conciliar_automatico")
    val conciliarAutomatico = "0"
    override fun getId() = docEntry.toString()
}

/** PATCH da devolucao avulsa: passa a ser do contrato e sai da fila da rotina. */
internal class DevolucaoVinculada(private val docEntry: Int, @get:JsonProperty("U_venda_futura") val contrato: Int) : BatchId {
    @get:JsonProperty("U_conciliar_automatico")
    val conciliarAutomatico = "0"
    override fun getId() = docEntry.toString()
}
