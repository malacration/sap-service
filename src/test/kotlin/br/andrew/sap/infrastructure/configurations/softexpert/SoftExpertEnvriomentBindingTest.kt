package br.andrew.sap.infrastructure.configurations.softexpert

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource

/** Garante o nome da propriedade (o mesmo do Nota Agil) e o mapeamento da variavel de ambiente. */
class SoftExpertEnvriomentBindingTest {

    private val runner = ApplicationContextRunner().withUserConfiguration(SoftExpertEnvrioment::class.java)

    @Test
    fun `le softexpert api authorization`() {
        runner.withPropertyValues("softexpert.api.authorization=fake-key").run {
            assertEquals("fake-key", it.getBean(SoftExpertEnvrioment::class.java).authorization)
        }
    }

    @Test
    fun `le a variavel de ambiente SOFTEXPERT_API_AUTHORIZATION`() {
        runner.withInitializer { ctx ->
            ctx.environment.propertySources.addFirst(
                SystemEnvironmentPropertySource(
                    StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                    mapOf<String, Any>("SOFTEXPERT_API_AUTHORIZATION" to "fake-env-key")
                )
            )
        }.run {
            assertEquals("fake-env-key", it.getBean(SoftExpertEnvrioment::class.java).authorization)
        }
    }

    @Test
    fun `nome antigo nao e lido e ausencia resulta em vazio (Basic)`() {
        runner.withPropertyValues("soft.expert.authorization=ignored").run {
            assertEquals("", it.getBean(SoftExpertEnvrioment::class.java).authorization)
        }
    }
}
