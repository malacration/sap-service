# SAP-SERVICE
Middleware para o SAP B1 Service Layer

Atualmente o projeto utiliza a stack do [spring boot](https://spring.io/).

## Como executar o projeto em produção

A maneira mais facil de se executar o projeto é utilizando docker.
O mais recomendado é com o docker compose - [Link de instação](https://docs.docker.com/compose/install/).


### Instruções basicas de como utilizar o docker compose

Para uma inicialização com bloqueio do terminal
```shell
docker compose up
```
Adicione o parameto -d para colocar o processo em segundo plano
```shell
docker compose up -d
```
Para verificar os logs da aplicação. O parameto -f colocar os logs em streamer no terminal. o parametro --tail=100 faz a leitura das 100 linhas a partir de EOF
```shell
docker compose logs
```

### Instruções basicas de como utilizar o docker.

```shell
docker run malacration/sap-service
```

## Requirements

Para building e execução é necessario:

- JDK 25 LTS (build e execução), Kotlin 2.4.21 e Gradle 9.8.2 pelo wrapper.

## Para executar localmente

```shell
./gradlew test bootJar
./gradlew bootRun
```

Teste local do Nota Agil sem a service account do Keycloak: `SAP_ROVEMA_SECURITY_DISABLED=true`
libera somente `POST /contas-pagar/pagamento-parcela/consulta`. **Somente teste local/homologacao;
a aplicacao recusa subir com profile de producao.** Ver
[docs/seguranca-desativada-local.md](docs/seguranca-desativada-local.md).

## SoftExpert

As chamadas SOAP ao SoftExpert autenticam pela API key do API Gateway quando
`SOFTEXPERT_API_AUTHORIZATION` (`softexpert.api.authorization`) está definida; sem ela, usam o HTTP Basic
legado. Ver [docs/softexpert-autenticacao.md](docs/softexpert-autenticacao.md).

## Compatibilidade da atualização

Spring Boot permanece em 3.5.16 para preservar os contratos Jackson 2. A migração para Boot 4 exige uma revisão separada; a linha 3.5 já encerrou o suporte comunitário.

A integração SOAP com o SoftExpert (`newWorkflowEditData`, `newAssocDocument`, `newDocument2`) não usa mais Apache Axis 1.4: é um cliente próprio em `services/softexpert/soap` (`RestClient` + envelope via StAX + parser XML com DOCTYPE desabilitado). Os WSDLs em `src/main/resources/wsdl` ficam só como referência do contrato; nada é gerado no build.

A validação local da atualização executou 1.354 testes sem falhas e gerou o JAR com Java 25. Operações em SAP e SoftExpert reais precisam de homologação com esses serviços.
