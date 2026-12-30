package br.andrew.sap.infrastructure.create.udo

import br.andrew.sap.model.entity.DbType
import br.andrew.sap.model.entity.FieldMd
import br.andrew.sap.model.entity.UDOObjType
import br.andrew.sap.model.entity.UserDefinedObject
import br.andrew.sap.model.enums.YesNo
import br.andrew.sap.model.sap.sistema.TableMd
import br.andrew.sap.model.sap.sistema.TbType
import br.andrew.sap.services.structs.UserFieldsMDService
import br.andrew.sap.services.structs.UserObjectsMDService
import br.andrew.sap.services.structs.UserTablesMDService
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile

@Configuration
@Profile("!test")
@ConditionalOnProperty(value = ["fields.vf"], havingValue = "true", matchIfMissing = false)
class VinculoAdiantamentoLogConfiguration(
    tableService: UserTablesMDService,
    fieldService: UserFieldsMDService,
    udoService: UserObjectsMDService,
) {
    init {
        tableService.findOrCreate(TableMd("AR_CF_ADT_VINCULO", "Log adiantamento VF", TbType.bott_MasterData))
        val tabela = "@AR_CF_ADT_VINCULO"
        listOf(
            FieldMd("Contrato", "Contrato", tabela, DbType.db_Numeric),
            FieldMd("Tipo", "Tipo da operacao", tabela, DbType.db_Alpha),
            FieldMd("NovoEntry", "Novo DocEntry", tabela, DbType.db_Numeric),
            FieldMd("NovoNum", "Novo DocNum", tabela, DbType.db_Numeric),
            FieldMd("NovoValor", "Valor novo", tabela, DbType.db_Float),
            FieldMd("Antigos", "Adiantamentos anteriores", tabela, DbType.db_Memo),
            FieldMd("Devolucoes", "Devolucoes geradas", tabela, DbType.db_Memo),
            FieldMd("Saldo", "Saldo necessario", tabela, DbType.db_Float),
            FieldMd("Diferenca", "Diferenca", tabela, DbType.db_Float),
            FieldMd("Usuario", "Usuario", tabela, DbType.db_Alpha),
            FieldMd("UsuarioId", "ID usuario", tabela, DbType.db_Alpha),
            FieldMd("Data", "Data", tabela, DbType.db_Date),
            FieldMd("Hora", "Hora", tabela, DbType.db_Alpha),
        ).forEach { fieldService.findOrCreate(it) }
        udoService.findOrCreate(UserDefinedObject("AR_CF_ADT_VINCULO", "Log adiantamento VF", "AR_CF_ADT_VINCULO", UDOObjType.boud_MasterData, YesNo.tNO))
    }
}
