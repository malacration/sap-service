package br.andrew.sap.services.pricing

import br.andrew.sap.model.sistema.LiberacaoDesconto
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.abstracts.EntitiesService
import br.andrew.sap.services.security.AuthService
import org.springframework.stereotype.Service
import org.springframework.web.client.RestTemplate
import java.time.Clock
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * Monta e grava os registros de @LIB_DESCONTO. Na troca o registro vai no mesmo batch do contrato
 * (so existe se a troca gravou); na venda aprovada ele e gravado antes de reenviar o documento,
 * que leva o Code em U_lib_desconto.
 */
@Service
class LiberacaoDescontoService(env: SapEnvrioment, restTemplate: RestTemplate, authService: AuthService) :
    EntitiesService<LiberacaoDesconto>(env, restTemplate, authService) {

    internal var clock: Clock = Clock.systemDefaultZone()

    override fun path(): String = "/b1s/v1/LIB_DESCONTO"

    fun montar(regra: String, tipoDoc: String, docEntry: Int?, cardCode: String, filial: String?,
               liberadoPor: Pessoa, solicitante: Pessoa, itens: List<AvaliacaoDesconto>,
               tetoLiberado: Double? = null, autorizacao: Int? = null, status: String = "CONSUMIDA"): LiberacaoDesconto {
        val agora = LocalDateTime.now(clock)
        return LiberacaoDesconto(
            Code = UUID.randomUUID().toString().replace("-", ""),
            Name = "$regra ${docEntry ?: ""}".trim().take(100),
            U_regra = regra,
            U_tipoDoc = tipoDoc,
            U_docEntry = docEntry,
            U_cardCode = cardCode,
            U_filial = filial,
            U_liberadoPor = liberadoPor.nome.take(100),
            U_liberadoPorId = liberadoPor.id.take(50),
            U_solicitante = solicitante.nome.take(100),
            U_solicitanteId = solicitante.id.take(50),
            U_criadoEm = agora.toLocalDate().toString(),
            U_hora = agora.format(DateTimeFormatter.ofPattern("HH:mm:ss")),
            U_status = status,
            U_itens = itens(itens),
            U_tetoLiberado = tetoLiberado,
            U_autorizacao = autorizacao,
        )
    }

    fun registrar(liberacao: LiberacaoDesconto): LiberacaoDesconto = save(liberacao).tryGetValue()

    /** Liga a liberacao ao documento que a usou e marca como consumida (uso unico). */
    fun vincular(codigo: String, tipoDoc: String, docEntry: Int) {
        update(mapOf("U_tipoDoc" to tipoDoc, "U_docEntry" to docEntry, "U_status" to "CONSUMIDA"), codigo)
    }

    data class Pessoa(val id: String, val nome: String)

    companion object {
        /** Uma linha por item: o teto da comissao NO MOMENTO e o desconto aplicado. */
        fun itens(itens: List<AvaliacaoDesconto>): String = itens.joinToString("\n") {
            "${it.itemCode};tabela=${it.idTabela};comissao=${it.comissao ?: ""};teto=${it.teto};desconto=${it.desconto}"
        }
    }
}
