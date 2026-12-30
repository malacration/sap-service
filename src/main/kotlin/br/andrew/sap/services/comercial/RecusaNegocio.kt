package br.andrew.sap.services.comercial

/**
 * Recusa de regra de negocio, com mensagem para o usuario: vira 4xx sem alertar no Telegram. IllegalStateException e
 * IllegalArgumentException comuns podem ser falha tecnica (consulta nao publicada, valor faltando) e continuam 500 com alerta.
 */
interface RecusaNegocio

/** A situacao do contrato ou do cadastro nao permite a acao: 409. */
class SituacaoRecusadaException(mensagem: String) : IllegalStateException(mensagem), RecusaNegocio

/** O pedido do usuario e invalido: 400. */
class PedidoRecusadoException(mensagem: String) : IllegalArgumentException(mensagem), RecusaNegocio
