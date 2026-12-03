package br.andrew.sap.services.softexpert

import br.andrew.sap.services.softexpert.soap.NewAssocDocumentRequest
import br.andrew.sap.services.softexpert.soap.NewAssocDocumentResponse
import br.andrew.sap.services.softexpert.soap.NewDocument2Response
import br.andrew.sap.services.softexpert.soap.NewWorkflowEditDataRequest
import br.andrew.sap.services.softexpert.soap.NewWorkflowEditDataResponse
import br.andrew.sap.services.softexpert.soap.SoftExpertSoapClient
import br.andrew.sap.services.softexpert.soap.WorkflowEntity
import br.andrew.sap.services.softexpert.soap.WorkflowEntityAttribute
import org.springframework.stereotype.Service

@Service
class WorkFlowService(val soap : SoftExpertSoapClient) {

    fun criaFluxoAssinaatura(idProcess : String,
                             title : String,
                             data : Map<String,Map<String,String>> = mapOf()): NewWorkflowEditDataResponse {
        val entrys = data.map { (k, v) ->
            WorkflowEntity(k, v.map { (k2, v2) -> WorkflowEntityAttribute(k2, v2) })
        }

        val newWorkFlowData = NewWorkflowEditDataRequest(
            processId = idProcess,
            workflowTitle = title,
            entities = entrys,
        )
        return soap.newWorkflowEditData(newWorkFlowData).also {
            if(it.status != "SUCCESS") throw Exception("Erro SE ${it.detail}")
        }
    }

    fun associa(activity : String, taskInstance: NewWorkflowEditDataResponse, document: NewDocument2Response): NewAssocDocumentResponse {
        return associa(activity,
            taskInstance.recordId ?: throw Exception("Erro SE RecordID ausente na criacao do fluxo"),
            document.recordId ?: throw Exception("Erro SE RecordID ausente na criacao do documento"))
    }

    fun associa(activity : String, taskInstance: String, document: String): NewAssocDocumentResponse {
        return soap.newAssocDocument(NewAssocDocumentRequest(
            workflowId = taskInstance,
            activityId = activity,
            documentId = document,
        )).also {
            if(it.status != "SUCCESS") throw Exception("Erro SE ${it.detail}")
        }
    }
}
