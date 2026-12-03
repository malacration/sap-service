package br.andrew.sap.infrastructure.configurations

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.converter.StringHttpMessageConverter
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter
import tools.jackson.databind.json.JsonMapper

/**
 * Os dois conversores que o Spring Boot 3 registrava como beans e o Boot 4 deixou de registrar
 * (passou a usar customizers).
 *
 * Quem depende deles e o Spring Data REST: ele poe na frente de todos um ExceptionHandlerExceptionResolver
 * que atende TODO @ExceptionHandler da aplicacao (inclusive o ControllerAdviceExceptionHandler) usando os
 * HttpMessageConverter que forem beans e, por ultimo, um conversor proprio com INDENT_OUTPUT. Sem estes
 * beans o ErroDto passava a sair indentado e com outro mapper.
 *
 * O Boot 4 continua usando estes beans no RestTemplateBuilder/RestClient (como o Boot 3 fazia).
 */
@Configuration
class HttpMessageConvertersConfig {

    /** Igual ao `mappingJackson2HttpMessageConverter` do Boot 3: o mapper do Boot (ver JacksonTimeZoneConfig). */
    @Bean
    fun jacksonJsonHttpMessageConverter(jsonMapper: JsonMapper): JacksonJsonHttpMessageConverter =
        JacksonJsonHttpMessageConverter(jsonMapper)

    /** Igual ao `stringHttpMessageConverter` do Boot 3 (UTF-8, sem o header Accept-Charset). */
    @Bean
    fun stringHttpMessageConverter(): StringHttpMessageConverter =
        StringHttpMessageConverter(Charsets.UTF_8).also { it.setWriteAcceptCharset(false) }
}
