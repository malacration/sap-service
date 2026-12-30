package br.andrew.sap.json

import br.andrew.sap.infrastructure.json.JacksonMappers
import br.andrew.sap.infrastructure.odata.OData
import br.andrew.sap.model.sap.sistema.SapUser
import tools.jackson.module.kotlin.jacksonTypeRef
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test

class SapUserJsonTest {

    @Test
    fun test(){
        val mapper = JacksonMappers.kotlin()
        val sapUser = mapper.readValue(json,jacksonTypeRef<OData>()).tryGetValue<SapUser>()
        Assertions.assertEquals(999,sapUser.internalKey)
    }

    val json = "{\n" +
            "   \"odata.metadata\" : \"https://192.0.2.10:50000/b1s/v1/\$metadata#Users/@Element\",\n" +
            "   \"InternalKey\" : 999,\n" +
            "   \"UserPassword\" : null,\n" +
            "   \"UserCode\" : \"USUARIO1\",\n" +
            "   \"UserName\" : \"Usuario de Teste\",\n" +
            "   \"Superuser\" : \"tYES\",\n" +
            "   \"eMail\" : null,\n" +
            "   \"MobilePhoneNumber\" : null,\n" +
            "   \"Defaults\" : null,\n" +
            "   \"FaxNumber\" : null,\n" +
            "   \"Branch\" : -2,\n" +
            "   \"Department\" : -2,\n" +
            "   \"LanguageCode\" : \"ln_Portuguese_Br\",\n" +
            "   \"Locked\" : \"tNO\",\n" +
            "   \"Group\" : \"ug_Regular\",\n" +
            "   \"MaxDiscountGeneral\" : 100.0,\n" +
            "   \"MaxDiscountSales\" : 100.0,\n" +
            "   \"MaxDiscountPurchase\" : 100.0,\n" +
            "   \"CashLimit\" : \"tNO\",\n" +
            "   \"MaxCashAmtForIncmngPayts\" : 0.0,\n" +
            "   \"LastLogoutDate\" : \"2020-01-01\",\n" +
            "   \"LastLoginTime\" : \"08:00:00\",\n" +
            "   \"LastLogoutTime\" : \"08:00:00\",\n" +
            "   \"LastPasswordChangeTime\" : \"08:00:00\",\n" +
            "   \"LastPasswordChangedBy\" : \"USUARIO2\",\n" +
            "   \"UserPermission\" : [],\n" +
            "   \"UserActionRecord\" : [\n" +
            "      {\n" +
            "         \"UserCode\" : \"USUARIO1\",\n" +
            "         \"Action\" : \"actionLogin\",\n" +
            "         \"ActionBy\" : \"USUARIO1\",\n" +
            "         \"ClientIP\" : \"192.0.2.11\",\n" +
            "         \"ClientName\" : \"COMPUTADOR-1\",\n" +
            "         \"ActionDate\" : \"2020-01-01\",\n" +
            "         \"ActionTime\" : \"08:01:00\",\n" +
            "         \"WindowsSession\" : 2,\n" +
            "         \"WindowsUser\" : \"usuario\",\n" +
            "         \"ProcessName\" : \"SAP Business One.exe\",\n" +
            "         \"ProcessID\" : 1000,\n" +
            "         \"AliveDuration\" : 0\n" +
            "      },\n" +
            "      {\n" +
            "         \"UserCode\" : \"USUARIO1\",\n" +
            "         \"Action\" : \"actionLogoff\",\n" +
            "         \"ActionBy\" : \"USUARIO1\",\n" +
            "         \"ClientIP\" : \"192.0.2.11\",\n" +
            "         \"ClientName\" : \"COMPUTADOR-1\",\n" +
            "         \"ActionDate\" : \"2020-01-01\",\n" +
            "         \"ActionTime\" : \"08:02:00\",\n" +
            "         \"WindowsSession\" : 2,\n" +
            "         \"WindowsUser\" : \"usuario\",\n" +
            "         \"ProcessName\" : \"SAP Business One.exe\",\n" +
            "         \"ProcessID\" : 1000,\n" +
            "         \"AliveDuration\" : 0\n" +
            "      },\n" +
            "      {\n" +
            "         \"UserCode\" : \"USUARIO1\",\n" +
            "         \"Action\" : \"actionLoginFail\",\n" +
            "         \"ActionBy\" : \"USUARIO1\",\n" +
            "         \"ClientIP\" : \"192.0.2.11\",\n" +
            "         \"ClientName\" : \"COMPUTADOR-2\",\n" +
            "         \"ActionDate\" : \"2020-01-02\",\n" +
            "         \"ActionTime\" : \"08:03:00\",\n" +
            "         \"WindowsSession\" : -1,\n" +
            "         \"WindowsUser\" : null,\n" +
            "         \"ProcessName\" : null,\n" +
            "         \"ProcessID\" : 1000,\n" +
            "         \"AliveDuration\" : 0\n" +
            "      },\n" +
            "      {\n" +
            "         \"UserCode\" : \"USUARIO1\",\n" +
            "         \"Action\" : \"actionLogin\",\n" +
            "         \"ActionBy\" : \"USUARIO1\",\n" +
            "         \"ClientIP\" : \"192.0.2.11\",\n" +
            "         \"ClientName\" : \"COMPUTADOR-1\",\n" +
            "         \"ActionDate\" : \"2020-01-03\",\n" +
            "         \"ActionTime\" : \"08:04:00\",\n" +
            "         \"WindowsSession\" : 2,\n" +
            "         \"WindowsUser\" : \"usuario\",\n" +
            "         \"ProcessName\" : \"SAP Business One.exe\",\n" +
            "         \"ProcessID\" : 1000,\n" +
            "         \"AliveDuration\" : 8519\n" +
            "      },\n" +
            "      {\n" +
            "         \"UserCode\" : \"USUARIO1\",\n" +
            "         \"Action\" : \"actionLogoff\",\n" +
            "         \"ActionBy\" : \"USUARIO1\",\n" +
            "         \"ClientIP\" : \"192.0.2.11\",\n" +
            "         \"ClientName\" : \"COMPUTADOR-1\",\n" +
            "         \"ActionDate\" : \"2020-01-03\",\n" +
            "         \"ActionTime\" : \"08:05:00\",\n" +
            "         \"WindowsSession\" : 2,\n" +
            "         \"WindowsUser\" : \"usuario\",\n" +
            "         \"ProcessName\" : \"SAP Business One.exe\",\n" +
            "         \"ProcessID\" : 1000,\n" +
            "         \"AliveDuration\" : 0\n" +
            "      },\n" +
            "      {\n" +
            "         \"UserCode\" : \"USUARIO1\",\n" +
            "         \"Action\" : \"actionLogin\",\n" +
            "         \"ActionBy\" : \"USUARIO1\",\n" +
            "         \"ClientIP\" : \"192.0.2.11\",\n" +
            "         \"ClientName\" : \"COMPUTADOR-1\",\n" +
            "         \"ActionDate\" : \"2020-01-03\",\n" +
            "         \"ActionTime\" : \"08:06:00\",\n" +
            "         \"WindowsSession\" : 2,\n" +
            "         \"WindowsUser\" : \"usuario\",\n" +
            "         \"ProcessName\" : \"SAP Business One.exe\",\n" +
            "         \"ProcessID\" : 1000,\n" +
            "         \"AliveDuration\" : 0\n" +
            "      },\n" +
            "      {\n" +
            "         \"UserCode\" : \"USUARIO1\",\n" +
            "         \"Action\" : \"actionLoginFail\",\n" +
            "         \"ActionBy\" : \"USUARIO1\",\n" +
            "         \"ClientIP\" : \"192.0.2.11\",\n" +
            "         \"ClientName\" : \"COMPUTADOR-2\",\n" +
            "         \"ActionDate\" : \"2020-01-03\",\n" +
            "         \"ActionTime\" : \"08:07:00\",\n" +
            "         \"WindowsSession\" : -1,\n" +
            "         \"WindowsUser\" : null,\n" +
            "         \"ProcessName\" : null,\n" +
            "         \"ProcessID\" : 1000,\n" +
            "         \"AliveDuration\" : 0\n" +
            "      },\n" +
            "      {\n" +
            "         \"UserCode\" : \"USUARIO1\",\n" +
            "         \"Action\" : \"actionLogoff\",\n" +
            "         \"ActionBy\" : \"USUARIO1\",\n" +
            "         \"ClientIP\" : \"192.0.2.11\",\n" +
            "         \"ClientName\" : \"COMPUTADOR-1\",\n" +
            "         \"ActionDate\" : \"2020-01-04\",\n" +
            "         \"ActionTime\" : \"08:08:00\",\n" +
            "         \"WindowsSession\" : 2,\n" +
            "         \"WindowsUser\" : \"usuario\",\n" +
            "         \"ProcessName\" : \"SAP Business One.exe\",\n" +
            "         \"ProcessID\" : 1000,\n" +
            "         \"AliveDuration\" : 0\n" +
            "      },\n" +
            "      {\n" +
            "         \"UserCode\" : \"USUARIO1\",\n" +
            "         \"Action\" : \"actionLogin\",\n" +
            "         \"ActionBy\" : \"USUARIO1\",\n" +
            "         \"ClientIP\" : \"192.0.2.11\",\n" +
            "         \"ClientName\" : \"COMPUTADOR-1\",\n" +
            "         \"ActionDate\" : \"2020-01-04\",\n" +
            "         \"ActionTime\" : \"08:09:00\",\n" +
            "         \"WindowsSession\" : 2,\n" +
            "         \"WindowsUser\" : \"usuario\",\n" +
            "         \"ProcessName\" : \"SAP Business One.exe\",\n" +
            "         \"ProcessID\" : 1000,\n" +
            "         \"AliveDuration\" : 61\n" +
            "      },\n" +
            "      {\n" +
            "         \"UserCode\" : \"USUARIO1\",\n" +
            "         \"Action\" : \"actionLoginFail\",\n" +
            "         \"ActionBy\" : \"USUARIO1\",\n" +
            "         \"ClientIP\" : \"192.0.2.12\",\n" +
            "         \"ClientName\" : \"COMPUTADOR-3\",\n" +
            "         \"ActionDate\" : \"2020-01-04\",\n" +
            "         \"ActionTime\" : \"08:10:00\",\n" +
            "         \"WindowsSession\" : -1,\n" +
            "         \"WindowsUser\" : null,\n" +
            "         \"ProcessName\" : null,\n" +
            "         \"ProcessID\" : 1000,\n" +
            "         \"AliveDuration\" : 0\n" +
            "      }\n" +
            "   ],\n" +
            "   \"UserGroupByUser\" : [\n" +
            "      {\n" +
            "         \"USERId\" : 999,\n" +
            "         \"GroupId\" : 8,\n" +
            "         \"StartDate\" : null,\n" +
            "         \"DueDate\" : null\n" +
            "      }\n" +
            "   ],\n" +
            "   \"UserBranchAssignment\" : [\n" +
            "      {\n" +
            "         \"UserCode\" : \"USUARIO1\",\n" +
            "         \"BPLID\" : 2\n" +
            "      },\n" +
            "      {\n" +
            "         \"UserCode\" : \"USUARIO1\",\n" +
            "         \"BPLID\" : 3\n" +
            "      },\n" +
            "      {\n" +
            "         \"UserCode\" : \"USUARIO1\",\n" +
            "         \"BPLID\" : 4\n" +
            "      },\n" +
            "      {\n" +
            "         \"UserCode\" : \"USUARIO1\",\n" +
            "         \"BPLID\" : 5\n" +
            "      },\n" +
            "      {\n" +
            "         \"UserCode\" : \"USUARIO1\",\n" +
            "         \"BPLID\" : 6\n" +
            "      },\n" +
            "      {\n" +
            "         \"UserCode\" : \"USUARIO1\",\n" +
            "         \"BPLID\" : 7\n" +
            "      },\n" +
            "      {\n" +
            "         \"UserCode\" : \"USUARIO1\",\n" +
            "         \"BPLID\" : 8\n" +
            "      },\n" +
            "      {\n" +
            "         \"UserCode\" : \"USUARIO1\",\n" +
            "         \"BPLID\" : 9\n" +
            "      },\n" +
            "      {\n" +
            "         \"UserCode\" : \"USUARIO1\",\n" +
            "         \"BPLID\" : 10\n" +
            "      },\n" +
            "      {\n" +
            "         \"UserCode\" : \"USUARIO1\",\n" +
            "         \"BPLID\" : 11\n" +
            "      },\n" +
            "      {\n" +
            "         \"UserCode\" : \"USUARIO1\",\n" +
            "         \"BPLID\" : 12\n" +
            "      },\n" +
            "      {\n" +
            "         \"UserCode\" : \"USUARIO1\",\n" +
            "         \"BPLID\" : 13\n" +
            "      },\n" +
            "      {\n" +
            "         \"UserCode\" : \"USUARIO1\",\n" +
            "         \"BPLID\" : 14\n" +
            "      },\n" +
            "      {\n" +
            "         \"UserCode\" : \"USUARIO1\",\n" +
            "         \"BPLID\" : 15\n" +
            "      }\n" +
            "   ]\n" +
            "}\n"
}
