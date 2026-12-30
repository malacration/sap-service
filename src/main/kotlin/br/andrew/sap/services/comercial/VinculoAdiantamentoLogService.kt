package br.andrew.sap.services.comercial

import br.andrew.sap.model.self.vendafutura.VinculoAdiantamentoLog
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.abstracts.EntitiesService
import br.andrew.sap.services.security.AuthService
import org.springframework.stereotype.Service
import org.springframework.web.client.RestTemplate

@Service
class VinculoAdiantamentoLogService(env: SapEnvrioment, restTemplate: RestTemplate, authService: AuthService) :
    EntitiesService<VinculoAdiantamentoLog>(env, restTemplate, authService) {
    override fun path(): String = "/b1s/v1/AR_CF_ADT_VINCULO"
}
