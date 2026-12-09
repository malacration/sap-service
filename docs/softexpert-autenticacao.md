# SoftExpert SOAP — autenticação

As chamadas SOAP ao SoftExpert (`newWorkflowEditData` e `newAssocDocument` no workflow `wf_ws.php`,
`newDocument2` no documento `dc_ws.php`, usadas por `WorkFlowService` e `DocumentExpertService`)
saem do cliente próprio `SoftExpertSoapClient` (`RestClient` + `HttpClient` do JDK, configurado em
`SoapConfig`) e vão para o API Gateway: `https://<host>/apigateway/se/ws/...` (endereço do WSDL;
`soft.expert.host` troca só o host).

## Propriedades

| Propriedade | Variável de ambiente | Uso |
| --- | --- | --- |
| `softexpert.api.authorization` | `SOFTEXPERT_API_AUTHORIZATION` | API key do API Gateway do SE (JWT gerado na interface do SE). |
| `soft.expert.user` / `soft.expert.password` | `SOFT_EXPERT_USER` / `SOFT_EXPERT_PASSWORD` | HTTP Basic (legado). |
| `soft.expert.host` | `SOFT_EXPERT_HOST` | Troca o host do endereço do WSDL (opcional). Aceita `rovema.softexpert.app` ou `https://rovema.softexpert.app`: só host (e porta explícita) são usados; `https` e o path `/apigateway/se/ws/...` vêm do WSDL; user:senha numa URL é ignorado. Valor inválido impede a subida sem ser exibido. |

- **Com `softexpert.api.authorization` preenchida** (modo recomendado; obrigatório desde que o SE
  ativou MFA): o valor vai **cru** no header `Authorization: <valor>`, **sem** `Bearer`, em toda
  requisição SOAP (workflow e documento). User/password não são usados — a requisição tem um único
  header `Authorization`. Espaços/quebras de linha nas pontas são removidos. No meio do valor só
  são aceitos ASCII visível e espaço: quebra de linha, TAB, outros caracteres de controle ou
  não-ASCII impedem a aplicação de subir (a mensagem não mostra o valor).
- **Vazia ou ausente**: comportamento anterior, HTTP Basic com `soft.expert.user`/`password`.

Na inicialização a aplicação loga qual modo está ativo (`autenticacao por API key` ou
`autenticacao HTTP Basic`), nunca o valor da chave.

### Logs

O Apache Axis (que logava a requisição inteira em `DEBUG`, com o header `Authorization`) foi
removido. O `RestClient` do Spring não loga requisições e não há interceptor de log no
`RestClient` do SoftExpert (ao adicionar um, ele não pode registrar headers).

O `HttpClient` do JDK escreve os headers (inclusive `Authorization`) quando um diagnóstico está
ligado por system property: `jdk.httpclient.HttpClient.log`, `jdk.internal.httpclient.debug` ou
`jdk.internal.httpclient.hpack.debug`. Se qualquer um estiver definido (valor diferente de vazio
ou `false`), **a aplicação não sobe** (`JdkHttpClientDiagnostics`); a mensagem cita só o nome da
propriedade.

## Deploy

1. Gerar a API key na interface do SoftExpert. O nome da propriedade é o mesmo do Nota Ágil
   (`softexpert.api.authorization`), que já usa esse tipo de chave no API Gateway.
2. Definir `SOFTEXPERT_API_AUTHORIZATION` no ambiente do container (secret, nunca no repositório).
3. Fazer o deploy e conferir no log a linha `SoftExpert SOAP: autenticacao por API key`.

A ordem não importa: sem a variável, a versão nova continua em HTTP Basic.
