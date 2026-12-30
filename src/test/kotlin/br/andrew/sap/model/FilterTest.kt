package br.andrew.sap.model

import br.andrew.sap.infrastructure.odata.Condicao
import br.andrew.sap.infrastructure.odata.Filter
import br.andrew.sap.infrastructure.odata.Predicate
import br.andrew.sap.model.enums.Cancelled
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test

class FilterTest {

    @Test
    fun test(){
        val resultado = Filter().toString()
        Assertions.assertEquals("",resultado)
    }

    @Test
    fun startsWith(){
        val coluna = "Code"
        val comparador = Condicao.STARTS_WITH
        val valor = "a"
        val resultado = Filter(mutableListOf(Predicate(coluna,valor,comparador))).toString()
        Assertions.assertEquals("\$filter=startswith(Code, 'a')",resultado)
    }

    @Test
    fun condicaoIn(){
        val coluna = "Code"
        val comparador = Condicao.IN
        val valor = listOf<String>("francisco","gabriel")
        val resultado = Filter(mutableListOf(Predicate(coluna,valor,comparador))).toString()
        Assertions.assertEquals("\$filter=(Code eq 'francisco' or Code eq 'gabriel')",resultado)
    }

    @Test
    fun condicaoContains(){
        val coluna = "Code"
        val comparador = Condicao.CONTAINS
        val valor = "geovana"
        val resultado = Filter(mutableListOf(Predicate(coluna,valor,comparador))).toString()
        Assertions.assertEquals("\$filter=contains(Code, 'geovana')",resultado)
    }
    @Test
    fun filterSql(){
        val coluna = "Code"
        val comparador = Condicao.EQUAL
        val valor = "windson"
        val resultado = Filter(mutableListOf(Predicate(coluna,valor,comparador))).toSql()
        Assertions.assertEquals("Code='windson'",resultado)
    }

    @Test
    fun filterSqlVariosPredicados(){
        val coluna = "Code"
        val comparador = Condicao.EQUAL
        val valor = 1
        val resultado = Filter(
            Predicate(coluna,valor,comparador),
            Predicate("jose","rico",comparador)
        ).toSql()
        Assertions.assertEquals("Code=1&jose='rico'",resultado)
    }

    @Test
    fun `aspas no valor nao mudam a consulta`(){
        val valor = "x' or CardCode eq 'C1"
        val esperado = "'x'' or CardCode eq ''C1'"
        Assertions.assertEquals("\$filter=Code eq $esperado", Filter("Code",valor,Condicao.EQUAL).toString())
        Assertions.assertEquals("contains(Code, $esperado)", Predicate("Code",valor,Condicao.CONTAINS).toString())
        Assertions.assertEquals("(Code eq $esperado or Code eq 'b')", Predicate("Code",listOf(valor,"b"),Condicao.IN).toString())
        Assertions.assertEquals("Code=$esperado", Predicate("Code",valor,Condicao.EQUAL).toSql())
        Assertions.assertEquals("A/Code eq B/Code", Predicate("A/Code","B/Code",Condicao.EQUAL,true).toString(), "coluna com coluna vai como esta")
    }

    @Test
    fun in2String(){
        val resultado = Predicate("SequenceModel","39",Condicao.IN).toString()
        Assertions.assertEquals("SequenceModel eq '39'",resultado)
    }
}