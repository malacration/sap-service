package br.andrew.sap.model.sistema
data class StartProcessRequest<T>(
    val jobId: String,
    val params: T
)
