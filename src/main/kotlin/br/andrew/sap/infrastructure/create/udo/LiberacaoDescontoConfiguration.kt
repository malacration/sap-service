package br.andrew.sap.infrastructure.create.udo

import br.andrew.sap.model.entity.DbType
import br.andrew.sap.model.entity.FieldMd
import br.andrew.sap.model.entity.UDOObjType
import br.andrew.sap.model.entity.UserDefinedObject
import br.andrew.sap.model.entity.ValuesMd
import br.andrew.sap.model.enums.YesNo
import br.andrew.sap.model.sap.sistema.TableMd
import br.andrew.sap.model.sap.sistema.TbType
import br.andrew.sap.services.structs.UserFieldsMDService
import br.andrew.sap.services.structs.UserObjectsMDService
import br.andrew.sap.services.structs.UserTablesMDService
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile

/**
 * Registro de liberacao de desconto acima do limite da comissao (@LIB_DESCONTO), gravado so pelo
 * backend: na troca de venda futura liberada por DESCONTO_CONTRATO e na aprovacao de venda retida
 * por DESCONTO_ACIMA_COMISSAO. Sem exclusao (auditoria).
 *
 * U_lib_desconto no cabecalho dos documentos de marketing aponta para o registro: e a referencia
 * persistente que a TN de venda (sap-sql, nao implantada) aceita no lugar do OTP cru, sem janela de
 * tempo, para nao barrar o PATCH do desonerado depois da criacao.
 */
@Configuration
@Profile("!test")
@ConditionalOnProperty(value = ["fields.trava"], havingValue = "true", matchIfMissing = false)
class LiberacaoDescontoConfiguration(
    tableService: UserTablesMDService,
    fieldService: UserFieldsMDService,
    udoService: UserObjectsMDService,
) {
    init {
        tableService.findOrCreate(TableMd("LIB_DESCONTO", "Liberacao de desconto", TbType.bott_MasterData))
        val tabela = "@LIB_DESCONTO"
        listOf(
            FieldMd("regra", "Regra", tabela, DbType.db_Alpha).also { it.size = 30 },
            FieldMd("tipoDoc", "Tipo do documento", tabela, DbType.db_Alpha).also {
                it.size = 15
                it.ValidValuesMD = listOf(ValuesMd("CONTRATO_VF", "Contrato VF"), ValuesMd("PEDIDO", "Pedido"),
                    ValuesMd("COTACAO", "Cotacao"))
            },
            FieldMd("docEntry", "Documento", tabela, DbType.db_Numeric),
            FieldMd("autorizacao", "Autorizacao", tabela, DbType.db_Numeric),
            FieldMd("cardCode", "Cliente", tabela, DbType.db_Alpha).also { it.size = 50 },
            FieldMd("filial", "Filial", tabela, DbType.db_Alpha).also { it.size = 10 },
            FieldMd("liberadoPor", "Liberado por", tabela, DbType.db_Alpha).also { it.size = 100 },
            FieldMd("liberadoPorId", "ID liberador", tabela, DbType.db_Alpha).also { it.size = 50 },
            FieldMd("solicitante", "Solicitante", tabela, DbType.db_Alpha).also { it.size = 100 },
            FieldMd("solicitanteId", "ID solicitante", tabela, DbType.db_Alpha).also { it.size = 50 },
            FieldMd("criadoEm", "Criado em", tabela, DbType.db_Date),
            FieldMd("hora", "Hora", tabela, DbType.db_Alpha).also { it.size = 10 },
            FieldMd("status", "Situacao", tabela, DbType.db_Alpha).also {
                it.size = 15
                it.ValidValuesMD = listOf(ValuesMd("ATIVA", "Ativa"), ValuesMd("CONSUMIDA", "Consumida"),
                    ValuesMd("CANCELADA", "Cancelada"))
            },
            FieldMd("tetoLiberado", "Teto liberado (%)", tabela, DbType.db_Float),
            FieldMd("itens", "Itens liberados", tabela, DbType.db_Memo),
        ).forEach { fieldService.findOrCreate(it) }
        udoService.findOrCreate(UserDefinedObject("LIB_DESCONTO", "Liberacao de desconto", "LIB_DESCONTO",
            UDOObjType.boud_MasterData, YesNo.tNO))

        fieldService.findOrCreate(FieldMd("lib_desconto", "Liberacao de desconto", "OINV", DbType.db_Alpha).also { it.size = 50 })
    }
}
