package br.andrew.sap.infrastructure.configurations

import br.andrew.sap.infrastructure.json.JacksonMappers
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import tools.jackson.databind.cfg.DateTimeFeature
import tools.jackson.module.kotlin.KotlinModule
import java.util.*


/**
 * JsonMapper do Spring Boot (injetado como ObjectMapper, usado pelo STOMP, pelo RestTemplateBuilder e
 * pelo actuator). Roda antes do customizer do Boot (ordem 0): os mesmos defaults que o Boot 3 aplicava
 * no Jackson 2, e qualquer `spring.jackson.*` do ambiente continua valendo por cima.
 */
@Configuration
class JacksonTimeZoneConfig {

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    fun jacksonObjectMapperCustomization(): JsonMapperBuilderCustomizer {
        return JsonMapperBuilderCustomizer { builder ->
            JacksonMappers.bootDefaults(JacksonMappers.jackson2(builder))
                .defaultTimeZone(TimeZone.getDefault())
                .addModule(KotlinModule.Builder().build())
                .enable(DateTimeFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE)
        }
    }

    /** Depois do customizer do Boot, que sempre redefine o detector de construtores (ver JacksonMappers). */
    @Bean
    @Order(Ordered.LOWEST_PRECEDENCE)
    fun jacksonConstructorDetectorCustomization(): JsonMapperBuilderCustomizer =
        JsonMapperBuilderCustomizer { builder -> JacksonMappers.jackson2Creators(builder) }
}
