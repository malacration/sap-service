package br.andrew.sap.model.sistema
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.annotation.JsonNaming

@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy::class)
class Login(
        val userName: String,
        val password : String,
        val companyDB : String)