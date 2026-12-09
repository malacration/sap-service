# SoftExpert SOAP — autenticação

As chamadas SOAP ao SoftExpert (stubs Axis de workflow `wf_ws.php` e documento `dc_ws.php`, usadas
por `WorkFlowService` e `DocumentExpertService`) vão para o API Gateway:
`https://<host>/apigateway/se/ws/...` (endereço do WSDL; `soft.expert.host` troca só o host).

## Propriedades

| Propriedade | Variável de ambiente | Uso |
| --- | --- | --- |
| `softexpert.api.authorization` | `SOFTEXPERT_API_AUTHORIZATION` | API key do API Gateway do SE (JWT gerado na interface do SE). |
| `soft.expert.user` / `soft.expert.password` | `SOFT_EXPERT_USER` / `SOFT_EXPERT_PASSWORD` | HTTP Basic (legado). |
| `soft.expert.host` | `SOFT_EXPERT_HOST` | Troca o host do endereço do WSDL (opcional). Aceita `rovema.softexpert.app` ou `https://rovema.softexpert.app`: só host (e porta explícita) são usados; `https` e o path `/apigateway/se/ws/...` vêm do WSDL. |

- **Com `softexpert.api.authorization` preenchida** (modo recomendado; obrigatório desde que o SE
  ativou MFA): o valor vai **cru** no header `Authorization: <valor>`, **sem** `Bearer`, em toda
  requisição SOAP. User/password não são usados — a requisição tem um único header
  `Authorization`. Espaços/quebras de linha nas pontas são removidos; quebra de linha no meio do
  valor impede a aplicação de subir.
- **Vazia ou ausente**: comportamento anterior, HTTP Basic com `soft.expert.user`/`password`.

Na inicialização a aplicação loga qual modo está ativo (`autenticacao por API key` ou
`autenticacao HTTP Basic`), nunca o valor da chave.

### Logs do Axis

O `HTTPSender` do Axis 1.4 registra em `DEBUG` a requisição HTTP inteira, inclusive o header
`Authorization` (a API key ou o `Basic` de user/senha). Por isso `AxisLogGuard` (instalado ao
criar os stubs) aplica duas camadas:

1. **Independente do backend de log:** o logger estático do `HTTPSender` (e do
   `CommonsHTTPSender`) é trocado por um que descarta sempre `DEBUG`/`TRACE`. Vale com qualquer
   backend e com qualquer nível configurado depois. Se não for possível instalar (ex.: outra
   versão do Axis), a aplicação não sobe.
2. **Logback** (padrão do Spring Boot): um TurboFilter bloqueia `DEBUG`/`TRACE` de todo
   `org.apache.axis.*` e é recolocado se o logback for reconfigurado.

Ligar `logging.level.root=DEBUG`, `logging.level.org.apache.axis=DEBUG` ou trocar o nível pelo
actuator `/loggers` **não** reabilita esses logs (o nível pode até aparecer como DEBUG, mas nada é
escrito).

## Deploy

1. Gerar a API key na interface do SoftExpert. O nome da propriedade é o mesmo do Nota Ágil
   (`softexpert.api.authorization`), que já usa esse tipo de chave no API Gateway.
2. Definir `SOFTEXPERT_API_AUTHORIZATION` no ambiente do container (secret, nunca no repositório).
3. Fazer o deploy e conferir no log a linha `SoftExpert SOAP: autenticacao por API key`.

A ordem não importa: sem a variável, a versão nova continua em HTTP Basic.
