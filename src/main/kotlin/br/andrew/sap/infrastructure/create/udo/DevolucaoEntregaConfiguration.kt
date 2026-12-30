package br.andrew.sap.infrastructure.create.udo

import br.andrew.sap.model.entity.DbType
import br.andrew.sap.model.entity.FieldMd
import br.andrew.sap.services.structs.UserFieldsMDService
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile

/**
 * U_operacao_portal no cabecalho dos documentos de marketing: a devolucao de entrega emitida pelo
 * portal guarda a operacao que a gerou, e a nova tentativa de uma operacao com resultado desconhecido
 * acha a devolucao ja gravada em vez de emitir outra (DevolucaoEntregaVendaFuturaService).
 */
@Configuration
@Profile("!test")
@ConditionalOnProperty(value = ["fields.vf"], havingValue = "true", matchIfMissing = false)
class DevolucaoEntregaConfiguration(fieldService: UserFieldsMDService) {
    init {
        fieldService.findOrCreate(FieldMd("operacao_portal", "Operacao do portal", "OINV", DbType.db_Alpha).also { it.size = 100 })
        fieldService.findOrCreate(FieldMd("vf_contexto", "Contexto devolucao VF", "OINV", DbType.db_Alpha).also { it.size = 254 })
    }
}
