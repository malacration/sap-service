package br.andrew.sap.infrastructure

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.security.CorsConfig
import org.springframework.http.converter.HttpMessageConverters
import org.springframework.context.annotation.Configuration
import org.springframework.web.servlet.config.annotation.CorsRegistry
import org.springframework.web.servlet.config.annotation.EnableWebMvc
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

//sem os allowed* explicitos, o Spring aplica o default fraco do MVC (so
//GET/HEAD/POST) - por isso reaproveitamos a mesma config do CorsConfig
@Configuration
@EnableWebMvc
class WebConfig(private val corsConfig: CorsConfig) : WebMvcConfigurer {
    override fun addCorsMappings(registry: CorsRegistry) {
        registry.addMapping("/**")
            .allowedOriginPatterns(*corsConfig.allowedOriginPatterns.toTypedArray())
            .allowedMethods(*corsConfig.allowedMethods.toTypedArray())
            .allowedHeaders(*corsConfig.allowedHeaders.toTypedArray())
            .exposedHeaders(*corsConfig.exposedHeaders.toTypedArray())
            .allowCredentials(true)
    }

    //com @EnableWebMvc o MVC nunca usou o ObjectMapper do Boot, e sim o conversor padrao do Spring.
    //No Spring 7 esse padrao e o Jackson 3 com os defaults novos (ordem alfabetica, datas ISO, enum
    //por toString...): fixamos o equivalente ao do Spring 6 para o JSON do front-sap nao mudar
    override fun configureMessageConverters(builder: HttpMessageConverters.ServerBuilder) {
        builder.withJsonConverter(JacksonMappers.springHttpConverter())
    }
}