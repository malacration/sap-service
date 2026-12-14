package br.andrew.sap.infrastructure.json

import org.springframework.http.converter.HttpMessageConverter
import org.springframework.http.converter.HttpMessageConverters
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.cfg.DateTimeFeature
import tools.jackson.databind.cfg.MapperBuilder
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule

/**
 * Mappers do Jackson 3 com o comportamento que o projeto tinha no Jackson 2.
 *
 * O Jackson 3 mudou varios defaults: propriedades em ordem alfabetica, datas como texto ISO, enum
 * pelo toString(), erro ao receber null num primitivo, nao falha mais em propriedade desconhecida...
 * Sem isto o JSON trocado com o SAP e com o front-sap mudaria de forma silenciosa. Por isso toda
 * criacao de mapper passa por aqui, partindo de [JsonMapper.Builder.configureForJackson2].
 */
object JacksonMappers {

    /** Builder com os defaults do Jackson 2 puro (o antigo `ObjectMapper()`). */
    fun jackson2Builder(): JsonMapper.Builder = jackson2(JsonMapper.builder())

    /**
     * Defaults do Jackson 2 em qualquer builder (JSON ou YAML): as features de [MapperBuilder.configureForJackson2],
     * os nomes de getter do Jackson 2 ([Jackson2AccessorNaming]) e a escolha de construtor ([jackson2Creators]).
     */
    fun <B : MapperBuilder<*, B>> jackson2(builder: B): B =
        jackson2Creators(builder.configureForJackson2().accessorNaming(Jackson2AccessorNaming()))

    /**
     * O Jackson 3 passou a escolher um construtor com parametros mesmo quando a classe tem um sem
     * parametros (databind#5318), e o configureForJackson2() nao desfaz isso. Varios modelos do SAP
     * tem `class X()` com construtor secundario de conveniencia (ex.: BusinessPartner(cardName, type)):
     * sem isto o JSON do SAP passaria por esse construtor e falharia na falta do campo.
     * Mantem o restante do detector que ja estiver no builder.
     */
    fun <B : MapperBuilder<*, B>> jackson2Creators(builder: B): B = builder.constructorDetector(
        builder.baseSettings().constructorDetector.withAllowImplicitWithDefaultConstructor(false)
    )

    /** O antigo `ObjectMapper()`: Jackson 2 puro, sem modulo Kotlin. */
    fun plain(): JsonMapper = jackson2Builder().build()

    /** O antigo `ObjectMapper().registerModule(KotlinModule.Builder().build())` / `jacksonObjectMapper()`. */
    fun kotlin(): JsonMapper = jackson2Builder().addModule(KotlinModule.Builder().build()).build()

    /**
     * Ajustes que o `Jackson2ObjectMapperBuilder` do Spring aplicava por cima do Jackson 2 puro. Era
     * esse o mapper dos conversores padrao do Spring MVC (o projeto usa `@EnableWebMvc`, entao o MVC
     * nunca usou o ObjectMapper do Boot) e do `RestTemplate(...)` que fala com o Service Layer.
     */
    fun springDefaults(builder: JsonMapper.Builder): JsonMapper.Builder = builder
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .disable(MapperFeature.DEFAULT_VIEW_INCLUSION)

    /**
     * Ajustes que o Spring Boot 3 aplicava no ObjectMapper dele (equivale a
     * `spring.jackson.use-jackson2-defaults=true` do Boot 4): os do Spring mais datas e duracoes como texto.
     */
    fun bootDefaults(builder: JsonMapper.Builder): JsonMapper.Builder = springDefaults(builder)
        .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS, DateTimeFeature.WRITE_DURATIONS_AS_TIMESTAMPS)

    /**
     * Conversor JSON equivalente ao `MappingJackson2HttpMessageConverter` padrao do Spring 6. O construtor
     * com builder ainda registra os modulos achados no classpath (o Kotlin) e o mixin do ProblemDetail.
     */
    fun springHttpConverter(): JacksonJsonHttpMessageConverter =
        JacksonJsonHttpMessageConverter(springDefaults(jackson2Builder()))

    /** Conversores padrao de um `RestTemplate()`, so trocando o JSON por [springHttpConverter]. */
    fun restTemplateConverters(): List<HttpMessageConverter<*>> =
        HttpMessageConverters.forClient().registerDefaults()
            .withJsonConverter(springHttpConverter())
            .build()
            .toList()
}
