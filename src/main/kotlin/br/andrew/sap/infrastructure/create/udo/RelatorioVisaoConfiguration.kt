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

/**
 * Provisiona as visoes de relatorio (REL_VISAO) e a preferencia de visao padrao de cada usuario
 * (REL_VISAO_PREF). Os campos ja cobrem as visoes compartilhadas e as colunas calculadas das fases
 * seguintes, para nao precisar mexer em UDO existente depois (campo novo pede reiniciar o Service Layer).
 * CanLog = NO: com o log ligado o SAP copia o memo inteiro a cada gravacao.
 * Nome de tabela tem no maximo 19 posicoes e alias de campo 18; o Code do cadastro mestre, 30.
 */
@Configuration
@Profile("!test")
@ConditionalOnProperty(value = ["fields.relatorio-visao"], havingValue = "true", matchIfMissing = false)
class RelatorioVisaoConfiguration(
    val userFieldsMDService: UserFieldsMDService,
    val udoService: UserObjectsMDService,
    val tableService: UserTablesMDService
) {

    init {
        tableService.findOrCreate(TableMd("REL_VISAO", "Relatorio - Visao", TbType.bott_MasterData))
        tableService.findOrCreate(TableMd("REL_VISAO_PREF", "Relatorio - Visao padrao", TbType.bott_MasterData))

        listOf(
            FieldMd("Relatorio", "Relatorio", "@REL_VISAO", DbType.db_Alpha).also { it.size = 50 },
            FieldMd("Dono", "Dono", "@REL_VISAO", DbType.db_Alpha).also { it.size = 100 },
            FieldMd("DonoNome", "Nome do dono", "@REL_VISAO", DbType.db_Alpha).also { it.size = 100 },
            FieldMd("Visib", "Visibilidade", "@REL_VISAO", DbType.db_Alpha).also { it.size = 1; it.defaultValue = "P" },
            FieldMd("CopiaDe", "Copia de", "@REL_VISAO", DbType.db_Alpha).also { it.size = 50 },
            //Numeric sem size vira SMALLINT no HANA; o SL recusa size 11 sem editSize 11 (ver LancamentoRetornoConfiguration)
            FieldMd("Versao", "Versao", "@REL_VISAO", DbType.db_Numeric).also { it.size = 11; it.editSize = 11 },
            FieldMd("Alterado", "Alterado em", "@REL_VISAO", DbType.db_Alpha).also { it.size = 19 },
            FieldMd("Config", "Configuracao", "@REL_VISAO", DbType.db_Memo),

            FieldMd("Relatorio", "Relatorio", "@REL_VISAO_PREF", DbType.db_Alpha).also { it.size = 50 },
            FieldMd("Dono", "Dono", "@REL_VISAO_PREF", DbType.db_Alpha).also { it.size = 100 },
            FieldMd("Visao", "Visao", "@REL_VISAO_PREF", DbType.db_Alpha).also { it.size = 50 },
        ).forEach { userFieldsMDService.findOrCreate(it) }

        udoService.findOrCreate(
            UserDefinedObject("REL_VISAO", "Relatorio - Visao", "REL_VISAO", UDOObjType.boud_MasterData, CanLog = YesNo.tNO)
        )
        udoService.findOrCreate(
            UserDefinedObject("REL_VISAO_PREF", "Relatorio - Visao padrao", "REL_VISAO_PREF", UDOObjType.boud_MasterData, CanLog = YesNo.tNO)
        )
    }
}
