package br.andrew.sap.services.comercial.correcao

import br.andrew.sap.model.authentication.IdentidadePortal
import br.andrew.sap.model.authentication.User
import br.andrew.sap.model.self.vendafutura.TipoEventoContrato
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.batch.BatchRecusadoException
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.operacao.OperacaoIncertaException
import br.andrew.sap.services.comercial.operacao.OperacaoNaoGravadaException
import br.andrew.sap.services.comercial.TravaContratoVendaFutura
import br.andrew.sap.services.rastreio.CarimboPortal
import br.andrew.sap.services.rastreio.EventoContratoService
import br.andrew.sap.services.rastreio.HistoricoContratoService
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.web.client.HttpClientErrorException

/**
 * Contratos que so uma pessoa devolve as rotinas ([ContratosEmCorrecao]): os que esperam uma decisao ([CatalogoCorrecoes.excluidos])
 * e os que tem correcao em lote feita a mao no SAP, que o SAP sozinho nao prova ([AndamentoCorrecao.SEM_MARCA]). Nunca e automatico:
 * um admin escreve o motivo e diz quais correcoes aceita. So grava linhas do historico, num lote so: a decisao e, para cada correcao
 * aceita, a mesma linha de conclusao que a tela grava. Nenhum lancamento, documento ou contrato muda aqui.
 */
@Service
class DecisaoContratoService(
    private val catalogo: CatalogoCorrecoes,
    private val consulta: CorrecaoPendenciaConsulta,
    private val correcao: CorrecaoPendenciaService,
    private val eventos: EventoContratoService,
    private val historico: HistoricoContratoService,
    private val batch: BatchService,
    private val trava: TravaContratoVendaFutura,
) {
    private val logger = LoggerFactory.getLogger(DecisaoContratoService::class.java)

    /** Para os que se resolvem por uma correcao ([ContratoExcluido.resolvidoPor]) vale ela terminada, nao uma decisao escrita. */
    fun decididos(contratos: Collection<Int>): Set<Int> {
        val correcoes = catalogo.excluidos.filter { it.contrato in contratos }.mapNotNull { e -> e.resolvidoPor?.let(catalogo::buscar) }
        val marcas = if (correcoes.isEmpty()) emptyMap() else consulta.marcas(correcoes)
        val porCorrecao = correcoes.map { it.contrato }.toSet()
        return consulta.decisoes(contratos.filter { it !in porCorrecao && !catalogo.mantidoFora(it) }).keys + correcoes.filter { marcas[it.id]?.concluida == true }.map { it.contrato }
    }

    /** Os excluidos e os que tem correcao feita a mao, aceita ou nao. So le: a conclusao que falta fica para as rotinas gravarem. */
    fun listar(): List<ContratoExcluidoPrevia> {
        val excluidos = catalogo.excluidos.map { it.contrato }
        val todos = (excluidos + catalogo.itens.map { it.contrato }).distinct()
        val leituraDecisoes = Leitura { consulta.decisoes(todos) }
        val leituraPulados = Leitura { consulta.pulados(todos) }
        val andamento = correcao.andamentoSemGravar(catalogo.itens)
        val decisoes = leituraDecisoes.ler()
        val comDivergencia = catalogo.itens.filter { andamento[it.id] == AndamentoCorrecao.SEM_MARCA || it.contrato in decisoes }.map { it.contrato }
        return montar((excluidos + comDivergencia).distinct(), decisoes, andamento, leituraPulados.ler())
    }

    /**
     * [resolvidas] = ids das correcoes que o admin conferiu e aceita como feitas a mao; so valem as que o SAP mostra divergentes.
     * Repetir nao grava de novo: o Code e fixo, e a resposta traz a decisao de quem registrou primeiro. Correcao que ficou
     * divergente depois da decisao pode ser aceita em outro pedido, e o motivo fica na linha dela.
     */
    fun registrar(contrato: Int, motivo: String?, usuario: User, resolvidas: List<String> = emptyList()): ContratoExcluidoPrevia {
        val texto = validar(contrato, motivo, resolvidas)
        val excluido = catalogo.excluidos.any { it.contrato == contrato }
        val itens = catalogo.itens.filter { it.contrato == contrato }
        // com a trava, uma correcao que a tela esta aplicando agora nao parece feita a mao
        return if (resolvidas.isEmpty()) registrar(contrato, excluido, itens, emptySet(), texto, usuario) { }
        else trava.executar(contrato) { verificar -> registrar(contrato, excluido, itens, resolvidas.toSet(), texto, usuario, verificar) }
    }

    /** O que da para recusar sem ler o SAP. Devolve o texto como vai para o historico. */
    fun validar(contrato: Int, motivo: String?, resolvidas: List<String>): String {
        val itens = catalogo.itens.filter { it.contrato == contrato }
        require(catalogo.excluidos.any { it.contrato == contrato } || itens.isNotEmpty()) { "O contrato $contrato não está entre os que esperam decisão" }
        require(!catalogo.mantidoFora(contrato)) { "O contrato $contrato fica como está, por decisão já tomada: não há decisão a registrar e ele não pode ser liberado por aqui" }
        val correcao = catalogo.excluidos.singleOrNull { it.contrato == contrato }?.resolvidoPor
        require(correcao == null || resolvidas.isNotEmpty()) { "O contrato $contrato é liberado pela correção $correcao, na lista acima; não precisa de decisão" }
        val limite = if (resolvidas.isEmpty()) MOTIVO else MOTIVO_COM_CORRECAO
        val texto = motivo.orEmpty().trim().replace(ESPACOS, " ")
        require(texto.length in limite) { "Escreva a decisão tomada, com ${limite.first} a ${limite.last} caracteres" }
        val outras = resolvidas - itens.map { it.id }.toSet()
        require(outras.isEmpty()) { "Correções que não são do contrato $contrato: ${outras.joinToString()}" }
        return texto
    }

    private fun registrar(contrato: Int, excluido: Boolean, itens: List<CorrecaoPendencia>, resolvidas: Set<String>, texto: String,
                          usuario: User, verificar: () -> Unit): ContratoExcluidoPrevia {
        val leituraDecisoes = Leitura { consulta.decisoes(listOf(contrato)) }
        val leituraPulados = Leitura { consulta.pulados(listOf(contrato)) }
        val andamento = if (itens.isEmpty()) emptyMap() else correcao.andamentoSemGravar(itens)
        val aceitas = itens.filter { it.id in resolvidas && andamento[it.id] !in TERMINADAS }
        val naoFeitas = aceitas.filter { andamento[it.id] != AndamentoCorrecao.SEM_MARCA }.map { it.id }
        require(naoFeitas.isEmpty()) { "Ainda não foram feitas no SAP; aplique pela tela: ${naoFeitas.joinToString()}" }
        var decisoes = leituraDecisoes.ler()
        val decidido = contrato in decisoes
        if (!excluido && !decidido && aceitas.isEmpty()) {
            val divergentes = itens.filter { andamento[it.id] == AndamentoCorrecao.SEM_MARCA }.map { it.id }
            require(divergentes.isEmpty()) { "Confirme quais correções foram resolvidas à mão no SAP: ${divergentes.joinToString()}" }
            throw IllegalArgumentException("O contrato $contrato não está entre os que esperam decisão")
        }
        if (!decidido || aceitas.isNotEmpty()) {
            verificar()
            decisoes = gravar(contrato, !decidido, aceitas, texto, usuario)
        }
        return montar(listOf(contrato), decisoes, andamento + aceitas.associate { it.id to AndamentoCorrecao.CONCLUIDA },
            leituraPulados.ler()).single()
    }

    /** Devolve a decisao que ficou no historico, relida depois de gravar. */
    private fun gravar(contrato: Int, decisao: Boolean, aceitas: List<CorrecaoPendencia>, texto: String, usuario: User): Map<Int, DecisaoContrato> {
        val autor = CarimboPortal.atual() ?: IdentidadePortal.doLogin(usuario)
        fun evento(chave: String, detalhe: String) =
            historico.montar(contrato, TipoEventoContrato.CORRECAO_DECIDIDA, null, null, detalhe, null, null, autor, chave)
        val lote = BatchList()
        if (decisao) lote.add(BatchMethod.POST, evento(CHAVE, texto), eventos)
        aceitas.forEach { lote.add(BatchMethod.POST, evento(it.chaveConclusao, "Correção ${it.id} resolvida à mão no SAP: $texto"), eventos) }
        try {
            batch.run(lote)
        } catch (e: Exception) {
            val mensagem = (e as? HttpClientErrorException)?.responseBodyAsString ?: e.message
            // repetido: outro pedido gravou antes; o que faltar aparece na releitura
            if (!HistoricoContratoService.repetido(mensagem)) {
                logger.error("Decisao do contrato [{}] nao gravada: {}", contrato, mensagem, e)
                if (e is BatchRecusadoException || e is HttpClientErrorException)
                    throw OperacaoNaoGravadaException("O SAP recusou o registro da decisão; o contrato continua fora das rotinas", e)
            }
        }
        // resposta perdida: so o historico diz se entrou
        val decisoes = try {
            val marcas = Leitura { consulta.marcas(aceitas) }
            consulta.decisoes(listOf(contrato)).takeIf { contrato in it && marcas.ler().values.all { m -> m.concluida } }
        } catch (e: Exception) {
            logger.error("Decisao do contrato [{}]: historico nao lido depois de gravar", contrato, e); null
        }
        if (decisoes == null) throw OperacaoIncertaException("Não foi possível confirmar se a decisão foi gravada. Consulte a lista; registre de novo só se a decisão não aparecer.")
        logger.info("Contrato [{}]: decisao registrada por {}; correcoes aceitas como feitas a mao: {}", contrato, usuario.id, aceitas.map { it.id })
        return decisoes
    }

    private fun montar(contratos: List<Int>, decisoes: Map<Int, DecisaoContrato>, andamento: Map<String, AndamentoCorrecao>,
                       pulados: Map<Int, Int>): List<ContratoExcluidoPrevia> =
        contratos.map { contrato ->
            val excluido = catalogo.excluidos.singleOrNull { it.contrato == contrato }
            val itens = catalogo.itens.filter { it.contrato == contrato }
            val semRegistro = itens.filter { andamento[it.id] == AndamentoCorrecao.SEM_REGISTRO }.map { it.id }
            val pendentes = itens.filter { andamento[it.id] !in TERMINADAS }
            val decisao = decisoes[contrato]
            val liberado = excluido?.mantidoFora != true && pendentes.isEmpty() && semRegistro.isEmpty() && (excluido == null || excluido.resolvidoPor != null || decisao != null)
            ContratoExcluidoPrevia(contrato, excluido?.motivo ?: SEM_PROVA, excluido?.documentos ?: documentos(itens), decisao, pendentes.map { it.id },
                liberado, pendentes.filter { andamento[it.id] == AndamentoCorrecao.SEM_MARCA }.map { it.id },
                if (liberado) 0 else pulados[contrato] ?: 0, semRegistro, excluido?.resolvidoPor,
                true.takeIf { excluido?.mantidoFora == true })
        }

    private fun documentos(itens: List<CorrecaoPendencia>) = itens.flatMap { it.esperado.documentos }
        .map { if (it.nota) it.copy(tipo = "NOTA") else it }
        .filter { it.tipo in CatalogoCorrecoes.TIPOS_EXCLUIDOS }.map { DocumentoExcluido(it.tipo, it.docEntry, it.docNum.orEmpty()) }.distinct()

    companion object {
        private const val CHAVE = "CORRECAO-DECIDIDA"
        private const val SEM_PROVA = "Correção resolvida à mão no SAP: confira e registre a decisão"
        private val ESPACOS = Regex("\\s+")
        /** O historico guarda ate 254: maior seria cortado sem aviso. A linha da correcao aceita leva um prefixo. */
        private val MOTIVO = 10..254
        private val MOTIVO_COM_CORRECAO = 10..200
        private val TERMINADAS = setOf(AndamentoCorrecao.CONCLUIDA, AndamentoCorrecao.SEM_REGISTRO)
        fun codigo(contrato: Int) = "$CHAVE-C$contrato"
    }
}
