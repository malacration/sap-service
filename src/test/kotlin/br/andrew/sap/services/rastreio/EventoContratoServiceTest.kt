package br.andrew.sap.services.rastreio

import br.andrew.sap.infrastructure.configurations.RestTemplateConfig
import br.andrew.sap.model.sistema.SapEnvrioment
import br.andrew.sap.services.security.AuthService
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.web.client.RestTemplate
import java.time.Duration

class EventoContratoServiceTest {
    /** O ContratosEmCorrecao grava o historico segurando a vez das rotinas: sem prazo, um POST parado as parava ate reiniciar. */
    @Test
    fun `o Spring monta o historico com cliente proprio e prazo para responder`() {
        val comPrazo = RestTemplate()
        val config = mock<RestTemplateConfig> { on { diagnosticoRestTemplate(any(), any()) } doReturn comPrazo }
        AnnotationConfigApplicationContext().use { spring ->
            spring.registerBean(SapEnvrioment::class.java, java.util.function.Supplier { SapEnvrioment("http://sap", "u", "s", "HOMOLOG") })
            spring.registerBean(RestTemplateConfig::class.java, java.util.function.Supplier { config })
            spring.registerBean(AuthService::class.java, java.util.function.Supplier { mock<AuthService>() })
            spring.registerBean(RestTemplate::class.java, java.util.function.Supplier { RestTemplate() })
            spring.register(EventoContratoService::class.java)
            spring.refresh()
            assertSame(comPrazo, spring.getBean(EventoContratoService::class.java).getRestTemplate())
        }
        verify(config).diagnosticoRestTemplate(any(), argThat { this <= Duration.ofSeconds(20) })
    }
}
