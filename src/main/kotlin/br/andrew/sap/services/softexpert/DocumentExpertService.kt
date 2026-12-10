package br.andrew.sap.services.softexpert

import br.andrew.sap.services.softexpert.soap.NewDocument2Request
import br.andrew.sap.services.softexpert.soap.NewDocument2Response
import br.andrew.sap.services.softexpert.soap.SoftExpertFile
import br.andrew.sap.services.softexpert.soap.SoftExpertSoapClient
import com.itextpdf.html2pdf.ConverterProperties
import com.itextpdf.html2pdf.HtmlConverter
import org.apache.tika.Tika
import org.apache.tika.mime.MimeTypes
import org.springframework.stereotype.Service
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date

@Service
class DocumentExpertService(val soap : SoftExpertSoapClient) {

    fun getMockPdf(): ByteArray {
        val html = "<html><body><h1>Test</h1><p>This is a test.</p></body></html>"
        val pdfDest = ByteArrayOutputStream()
        val converterProperties = ConverterProperties()
        HtmlConverter.convertToPdf(html.byteInputStream(),
            pdfDest, converterProperties)
        return pdfDest.toByteArray()
    }

    fun save(documentName : String,
             title : String,
             category: String,
             data: ByteArray,
             date : Date = Date(),
             summary : String = ""): NewDocument2Response {
        val ext =  MimeTypes.getDefaultMimeTypes().forName(Tika().detect(data)).extension
        return soap.newDocument2(NewDocument2Request(
            categoryId = category,
            title = title,
            summary = summary,
            date = SimpleDateFormat("yyyy-MM-dd").format(date),
            files = listOf(SoftExpertFile(
                name = "${documentName}${ext}",
                content = data,
            )),
        )).also {
            if(it.status != "SUCCESS") throw Exception("Erro SE ${it.detail}")
        }

    }

}