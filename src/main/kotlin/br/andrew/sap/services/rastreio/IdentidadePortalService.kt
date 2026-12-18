package br.andrew.sap.services.rastreio

import br.andrew.sap.model.authentication.IdentidadePortal
import br.andrew.sap.model.authentication.User
import br.andrew.sap.services.cadastro.EmployeesInfoService
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service

/**
 * Completa a identidade do login com o colaborador do SAP: o EmployeeID de quem entrou como vendedor e o
 * e-mail do cadastro (OHEM.email). As consultas ficam em cache (EmployeesInfoService) e uma falha nelas
 * deixa a identidade so com o que o login trouxe: o rastreio nunca impede a gravacao.
 */
@Service
class IdentidadePortalService(private val colaboradores: EmployeesInfoService) {
    private val logger = LoggerFactory.getLogger(IdentidadePortalService::class.java)

    fun resolver(user: User): IdentidadePortal {
        val login = IdentidadePortal.doLogin(user)
        return try {
            val empId = login.empId ?: login.slpCode?.let { colaboradores.getEmployeeIdBySalesPersonCode(it) }
            val email = empId?.let { IdentidadePortal.emailValido(colaboradores.getContatoByEmployeeId(it)?.email) }
            login.copy(empId = empId, email = email ?: login.email)
        } catch (e: Exception) {
            logger.warn("Rastreio: colaborador do usuario {} {} nao lido no SAP: {}", user.origin, user.id, e.message)
            login
        }
    }

    /**
     * Quem criou o documento, pelos campos U_portal_* dele. O documento nao guarda o nome: ele vem do
     * cadastro do colaborador. Nulo quando o documento nao passou pelo portal.
     */
    fun criadorDe(campos: CamposPortal): IdentidadePortal? {
        val usuario = campos.criadoPor?.ifBlank { null } ?: return null
        val (empId, slpCode) = IdentidadePortal.lerCodigoSap(campos.criadoSap)
        val contato = try {
            empId?.let { colaboradores.getContatoByEmployeeId(it) }
        } catch (e: Exception) {
            logger.warn("Rastreio: colaborador {} nao lido no SAP: {}", empId, e.message)
            null
        }
        // sem o cadastro (falha, vendedor sem colaborador, nome vazio) o nome nao pode virar o login: o historico mostra
        val nome = contato?.nome?.trim()?.takeUnless { IdentidadePortal.nomeIdentifica(it, usuario) }
            ?: IdentidadePortal.nomeNeutro(empId, slpCode)
        return IdentidadePortal(nome, usuario, empId, slpCode, campos.criadoEmail)
    }
}
