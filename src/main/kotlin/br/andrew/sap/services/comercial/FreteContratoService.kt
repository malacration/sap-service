package br.andrew.sap.services.comercial

import br.andrew.sap.model.sap.cadastro.Localidade
import br.andrew.sap.model.sap.cadastro.Regiao
import br.andrew.sap.model.sap.partner.AddresType
import br.andrew.sap.model.sap.partner.BusinessPartner
import br.andrew.sap.services.cadastro.BusinessPartnersService
import br.andrew.sap.services.logistica.LocalidadeService
import br.andrew.sap.services.logistica.RegiaoService
import br.andrew.sap.services.comercial.troca.FreteTabela
import br.andrew.sap.services.comercial.troca.LocalFrete
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Dono unico da regra "regiao vigente da filial" e do calculo de frete a partir dela.
 *
 * O criterio `ativa && U_Filial == filial` estava repetido inline no DocumentForAngular e no
 * componente Angular do pedido; aqui ele tem um lugar so.
 *
 * Regra central: a regiao NUNCA vem gravada de lugar nenhum. Mesmo o contrato de venda futura,
 * que guarda um U_RegiaoCode, guarda-o apenas como historico - todo calculo resolve a regiao
 * vigente da filial no momento em que acontece. Se a regiao vigente mudou, e ela que vale.
 */
@Service
class FreteContratoService(
    val regiaoService: RegiaoService,
    val localidadeService: LocalidadeService,
    val businessPartnersService: BusinessPartnersService) {

    /**
     * A regiao que vale para a filial agora. Varias regioes podem cobrir a mesma localidade, mas
     * so uma fica ativa por filial - por isso a filial e obrigatoria para desambiguar.
     */
    fun regiaoVigente(filial: Int?): Regiao {
        if(filial == null)
            throw Exception("A filial do documento não foi informada, não dá para descobrir a região de frete")
        return regiaoService.getTodas(null)
            .firstOrNull { it.ativa && it.U_Filial == filial }
            ?: throw SituacaoRecusadaException("Não existe região de frete ativa para a filial $filial - ative uma região antes de calcular o frete")
    }

    /**
     * Frete de uma localidade na regiao vigente da filial.
     *
     * Falha em vez de devolver zero: cada uma das tres situacoes abaixo e cadastro faltando, e
     * seguir com frete zerado esconderia o problema ate virar divergencia de valor no documento.
     */
    fun calcula(filial: Int?, codLocalidade: Int, quantidade: Double): Double {
        val regiao = regiaoVigente(filial)
        val local = codLocalidade.toString()

        if(!regiao.temLocalidade(local))
            throw Exception("A localidade ${descreve(codLocalidade)} não está vinculada à região de frete " +
                "${regiao.Code} (a vigente da filial $filial) - vincule a localidade à região para calcular o frete")

        regiao.validaQuantidadeMinimaEntrega(quantidade)
        return regiao.calcularFrete(local, quantidade)
            ?: throw Exception("Não foi possível calcular o frete da localidade ${descreve(codLocalidade)} na " +
                "região ${regiao.Code} - falta a distância da localidade nessa região ou a faixa de preço " +
                "que cubra $quantidade unidades")
    }

    /**
     * Frete POR UNIDADE da tabela vigente, com a faixa escolhida pela quantidade de referencia.
     *
     * Usado pela troca: so a quantidade liquida adicionada paga frete novo, mas a faixa e o minimo
     * de entrega olham o contrato inteiro depois da troca (os itens novos vao nas mesmas cargas).
     *
     * Abaixo do minimo de entrega NAO lanca: devolve porUnidade nulo e quem chama decide (a troca
     * mantem o frete por unidade do contrato e avisa). Cadastro faltando (regiao, localidade,
     * distancia, faixa) lanca, como em calcula().
     */
    fun freteUnitario(filial: Int?, codLocalidade: Int, quantidadeReferencia: Double): FreteTabela {
        val regiao = regiaoVigente(filial)
        val local = codLocalidade.toString()
        if(!regiao.temLocalidade(local))
            throw Exception("A localidade ${descreve(codLocalidade)} não está vinculada à região de frete " +
                "${regiao.Code} (a vigente da filial $filial) - vincule a localidade à região para calcular o frete")
        val distancia = regiao.getDistancia(local)
            ?: throw Exception("Falta a distância da localidade ${descreve(codLocalidade)} na região ${regiao.Code}")
        val minimo = regiao.quantidadeMinimaEntrega()
        val custo = regiao.U_CustoTransporte ?: 0.0
        if(minimo != null && quantidadeReferencia < minimo)
            return FreteTabela(regiao.Code, codLocalidade, distancia, null, null, custo, quantidadeReferencia, minimo, null, regiao.nomeExibicao())
        val faixa = regiao.encontraFaixa(quantidadeReferencia)
            ?: throw Exception("A região ${regiao.Code} não tem faixa de preço que cubra $quantidadeReferencia unidades")
        val valorKm = faixa.U_ValorKm
            ?: throw Exception("A faixa de ${faixa.U_QtdeAte} unidades da região ${regiao.Code} está sem valor por km")
        val porUnidade = BigDecimal(((distancia / 100.0) * valorKm + custo).toString()).setScale(4, RoundingMode.HALF_UP)
        return FreteTabela(regiao.Code, codLocalidade, distancia, faixa.U_QtdeAte, valorKm, custo, quantidadeReferencia, minimo, porUnidade, regiao.nomeExibicao())
    }

    private fun Regiao.nomeExibicao(): String? = U_NomeRegiao?.takeIf { it.isNotBlank() } ?: Name?.takeIf { it.isNotBlank() }

    /**
     * Regiao e localidade so para exibir (previa da troca): regiao vigente da filial e nome da
     * localidade. Melhor esforco: cadastro faltando vira nulo, nunca erro.
     */
    fun localParaExibicao(filial: Int?, codLocalidade: Int?): LocalFrete {
        val regiao = try { regiaoVigente(filial) } catch (e: Exception) { null }
        return LocalFrete(regiao?.Code, regiao?.nomeExibicao(), codLocalidade, codLocalidade?.let { nomeLocalidade(it) })
    }

    fun nomeLocalidade(codLocalidade: Int): String? = try {
        localidadeService.getById("'$codLocalidade'").tryGetValue<Localidade>().Name?.takeIf { it.isNotBlank() }
    } catch (e: Exception) {
        null
    }

    /**
     * Endereco de entrega efetivamente usado e a localidade dele. Chave do endereco no SAP e
     * (nome, tipo).
     *
     * Quem chama tem que gravar o [EnderecoEntregaResolvido.addressName] no documento. Sem
     * shipToCode o SAP aplica o endereco padrao DELE, que nao e necessariamente o primeiro da
     * colecao - validar um e entregar no outro deixava o pedido ser recusado pela regiao errada,
     * ou aceito com entrega fora da regiao negociada.
     *
     * Sem shipToCode vale o endereco da [localidadePreferida], como a tela de retirada mostra ([padrao]); sem ela, o primeiro.
     */
    fun enderecoEntrega(cardCode: String, shipToCode: String?, addressType: AddresType, localidadePreferida: Int? = null): EnderecoEntregaResolvido {
        val bp = businessPartnersService.getById("'$cardCode'").tryGetValue<BusinessPartner>()
        val enderecos = bp.getAddresses().filter { it.addressType == addressType }

        val endereco = if(shipToCode.isNullOrBlank())
            enderecos.padrao(localidadePreferida)
                ?: throw SituacaoRecusadaException("O cliente $cardCode não possui endereço de entrega cadastrado")
        else
            enderecos.firstOrNull { it.addressName?.trim().equals(shipToCode.trim(), ignoreCase = true) }
                ?: throw PedidoRecusadoException("Endereço de entrega $shipToCode não encontrado no cliente $cardCode")

        val localidade = endereco.U_Localidade
            ?: throw SituacaoRecusadaException("O endereço de entrega '${endereco.addressName}' do cliente $cardCode não possui " +
                "localidade cadastrada - cadastre a localidade antes de continuar")

        return EnderecoEntregaResolvido(endereco.addressName, localidade)
    }

    /** Localidade do endereco de entrega escolhido. */
    fun localidadeDoEndereco(cardCode: String, shipToCode: String?, addressType: AddresType): Int {
        return enderecoEntrega(cardCode, shipToCode, addressType).localidade
    }

    /**
     * O endereco que a validacao usou. O nome tem que ir no shipToCode do documento, senao o SAP
     * escolhe o padrao dele e entrega em outro lugar.
     */
    class EnderecoEntregaResolvido(val addressName: String?, val localidade: Int)

    /**
     * "12 - MANICORE" quando da para buscar o nome, so o codigo quando nao da.
     *
     * A busca do nome so acontece montando mensagem de erro, e falha dela nunca pode mascarar o
     * erro de verdade - por isso o catch amplo.
     */
    fun descreve(codLocalidade: Int): String {
        val nome = nomeLocalidade(codLocalidade)
        return if(nome == null) "$codLocalidade" else "$codLocalidade - $nome"
    }
}
