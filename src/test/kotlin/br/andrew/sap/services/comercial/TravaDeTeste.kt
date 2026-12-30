package br.andrew.sap.services.comercial

import org.mockito.kotlin.mock
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.redis.core.StringRedisTemplate

/** Trava de verdade sem Redis (so nesta JVM), para os testes que montam controller ou schedule na mao. */
fun travaLocal() = TravaContratoVendaFutura(mock<ObjectProvider<StringRedisTemplate>>(), true)

/** Prazo folgado: a primeira consulta do teste carrega classes e pode passar do prazo da tela. */
fun leiturasDeTeste(trava: TravaContratoVendaFutura = travaLocal()) = LeiturasContratoNoPrazo(trava).also { it.prazo = java.time.Duration.ofSeconds(10) }
