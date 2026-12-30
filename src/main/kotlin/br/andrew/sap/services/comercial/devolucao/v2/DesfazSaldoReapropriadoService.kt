package br.andrew.sap.services.comercial.devolucao.v2

import br.andrew.sap.model.transaction.TransactionCodeTypes
import br.andrew.sap.model.transaction.UpdateTransactionCode
import br.andrew.sap.services.batch.BatchList
import br.andrew.sap.services.batch.BatchMethod
import br.andrew.sap.services.batch.BatchService
import br.andrew.sap.services.comercial.devolucao.Reclassificacao
import br.andrew.sap.services.journal.JournalEntriesService
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service

/**
 * Segunda devolucao parcial feita no SAP: a apropriacao ativa da nota ja e a do saldo que sobrou da primeira
 * (U_operacao_portal preenchido). Ela e cancelada, como na devolucao pelo portal, e quem chama reapropria o saldo
 * novo. Sem isso a devolucao cairia no caminho antigo, que credita um adiantamento novo e deixa o original sacado
 * pela mercadoria que voltou.
 *
 * Um changeset so: cancela a conciliacao, cancela a apropriacao com a data de hoje e volta o VFEC para VFET
 * (menos em mes bloqueado, em que o SAP nao deixa trocar o codigo).
 */
@Service
class DesfazSaldoReapropriadoService(
    private val apropriacaoDevolucao: ApropriacaoDevolucaoService,
    private val acoes: AcoesDevolucaoServiceLayer,
    private val batch: BatchService,
    private val lancamentos: JournalEntriesService,
) {
    private val logger = LoggerFactory.getLogger(DesfazSaldoReapropriadoService::class.java)

    /** Devolve os adiantamentos que a apropriacao sacava, para o saldo novo sair deles primeiro. */
    fun desfazer(nota: Int, reclassificacao: Reclassificacao, verificar: () -> Unit): List<Int> {
        val plano = apropriacaoDevolucao.planejar(nota, reclassificacao.transId, reclassificacao.codigo)
        check(plano.bloqueios.isEmpty()) { plano.bloqueios.joinToString(" ") { it.mensagem } }
        val apropriacao = checkNotNull(plano.apropriacao) { "Apropriação do saldo da nota $nota não encontrada" }
        check(!apropriacao.operacao.isNullOrBlank()) { "A apropriação ${apropriacao.docNum} não é de saldo de devolução" }
        val conciliacao = checkNotNull(plano.reconRedutora) { "Conciliação da apropriação ${apropriacao.docNum} não encontrada" }
        val hoje = checkNotNull(plano.dataHoje) { "Data do SAP indisponível" }
        val lote = BatchList()
            .add(BatchMethod.POST, AcoesDevolucaoServiceLayer.corpoCancelarConciliacao(conciliacao), acoes.cancelarConciliacao)
            .add(BatchMethod.POST, AcoesDevolucaoServiceLayer.corpoCancelarNota(apropriacao.docEntry, hoje), acoes.cancelarNotaComData)
        if (!apropriacaoDevolucao.mesBloqueado(reclassificacao.transId))
            lote.add(BatchMethod.PATCH, UpdateTransactionCode(reclassificacao.transId.toString(), TransactionCodeTypes.VFET), lancamentos)
        verificar()
        batch.run(lote)
        logger.info("Apropriacao {} (saldo de devolucao anterior, {}) da nota {} cancelada para a nova devolucao",
            apropriacao.docNum, apropriacao.operacao, nota)
        return plano.saques.map { it.adiantamento }.distinct()
    }
}
