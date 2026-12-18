package br.andrew.sap.services.documents

import br.andrew.sap.model.sap.documents.base.Document
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.rastreio.TipoCarimbo
import br.andrew.sap.services.security.AuthService
import br.andrew.sap.services.abstracts.EntitiesService
import org.springframework.stereotype.Service
import org.springframework.web.client.RestTemplate

@Service
class QuotationsService(env: SapEnvrioment,
                        restTemplate: RestTemplate,
                        authService: AuthService) :
        EntitiesService<Document>(env, restTemplate, authService) {

    override val carimbo = TipoCarimbo.DOCUMENTO

    override fun path(): String {
        return "/b1s/v1/Quotations"
    }

}