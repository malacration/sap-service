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
import org.springframework.context.annotation.DependsOn
import org.springframework.context.annotation.Profile

/**
 * Rastreio da venda futura:
 *  - U_portal_* no cabecalho dos documentos de marketing (declarado na OINV, vale para ORDR, OQUT, ODPI,
 *    ORIN...) e do contrato: quem criou e quem alterou por ultimo pelo portal (ver CarimboPortal);
 *  - @AR_CF_EVENTO: o historico do contrato, uma linha por acao, sem exclusao (ver HistoricoContratoService).
 */
@Configuration
@Profile("!test")
@DependsOn("contratoVendaFuturaConfiguration")
@ConditionalOnProperty(value = ["fields.vf"], havingValue = "true", matchIfMissing = false)
class RastreioContratoConfiguration(
    tableService: UserTablesMDService,
    fieldService: UserFieldsMDService,
    udoService: UserObjectsMDService,
) {
    init {
        listOf("OINV", "@AR_CONTRATO_FUTURO").forEach { tabela ->
            listOf(
                texto("portal_criado_por", "Portal: criado por", tabela, 100),
                texto("portal_criado_sap", "Portal: cod SAP criador", tabela, 30),
                texto("portal_criado_email", "Portal: e-mail criador", tabela, 100),
                // data e hora juntas, no fuso do negocio (yyyy-MM-ddTHH:mm:ss)
                texto("portal_criado_em", "Portal: criado em", tabela, 20),
                texto("portal_alterado_por", "Portal: alterado por", tabela, 100),
                texto("portal_alterado_sap", "Portal: cod SAP alterador", tabela, 30),
                texto("portal_alterado_email", "Portal: e-mail alterador", tabela, 100),
                texto("portal_alterado_em", "Portal: alterado em", tabela, 20),
            ).forEach { fieldService.findOrCreate(it) }
        }

        tableService.findOrCreate(TableMd("AR_CF_EVENTO", "Historico contrato VF", TbType.bott_MasterData))
        val eventos = "@AR_CF_EVENTO"
        listOf(
            FieldMd("Contrato", "Contrato", eventos, DbType.db_Numeric),
            texto("Tipo", "Tipo do evento", eventos, 30),
            texto("Nome", "Nome no portal", eventos, 100),
            texto("Usuario", "Usuario do portal", eventos, 100),
            FieldMd("EmpId", "Colaborador (OHEM)", eventos, DbType.db_Numeric),
            FieldMd("SlpCode", "Vendedor (OSLP)", eventos, DbType.db_Numeric),
            texto("Email", "E-mail", eventos, 100),
            FieldMd("Data", "Data", eventos, DbType.db_Date),
            texto("Hora", "Hora", eventos, 8),
            texto("DocTipo", "Tipo do documento", eventos, 20),
            FieldMd("DocEntry", "DocEntry do documento", eventos, DbType.db_Numeric),
            FieldMd("DocNum", "Numero do documento", eventos, DbType.db_Numeric),
            FieldMd("Valor", "Valor", eventos, DbType.db_Float),
            FieldMd("FreteAntes", "Frete antes", eventos, DbType.db_Float),
            FieldMd("FreteDepois", "Frete depois", eventos, DbType.db_Float),
            texto("Detalhe", "Detalhe", eventos, 254),
        ).forEach { fieldService.findOrCreate(it) }
        udoService.findOrCreate(UserDefinedObject("AR_CF_EVENTO", "Historico contrato VF", "AR_CF_EVENTO",
            UDOObjType.boud_MasterData, YesNo.tNO))
    }

    private fun texto(nome: String, descricao: String, tabela: String, tamanho: Int) =
        FieldMd(nome, descricao, tabela, DbType.db_Alpha).also { it.size = tamanho }
}
