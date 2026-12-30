package br.andrew.sap.services.structs

import br.andrew.sap.controllers.sistema.IndexController
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sistema.Query
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.model.exceptions.NotFoundException
import br.andrew.sap.services.security.AuthService
import br.andrew.sap.services.abstracts.EntitiesService
import org.slf4j.LoggerFactory
import org.springframework.http.RequestEntity
import org.springframework.stereotype.Service
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestTemplate


@Service
class QuerysServices(env: SapEnvrioment, restTemplate: RestTemplate,
                     authService: AuthService) : EntitiesService<Query>(env, restTemplate, authService) {

    override fun path(): String {
        return "/b1s/v1/SQLQueries"
    }

    val logger = LoggerFactory.getLogger(QuerysServices::class.java)

    /** False = o SAP nao gravou a view (o erro ja foi para o log). */
    fun replace(query: Query): Boolean {
        return try {
            val code = "'${query.sqlCode}'"
            this.getById(code)
            this.update(query,"$code")
            true
        }catch (t : HttpClientErrorException){
            if(t.statusCode == org.springframework.http.HttpStatus.NOT_FOUND){
                logger.info("INFO ao criar view ${query.sqlName}",t)
                handdleError(query)
            }else {
                logger.error("Erro ao criar view ${query.sqlName}",t)
                false
            }
        }catch (t: NotFoundException){
            handdleError(query)
        }
    }

    private fun handdleError(query : Query): Boolean {
        return try {
            this.save(query)
            true
        }catch (e : Exception){
            logger.error("Erro ao criar view ${query.sqlCode}",e)
            false
        }
    }
}
