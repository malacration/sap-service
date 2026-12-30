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

### Swagger UI (somente local)

O artefato de produção (bootJar/Docker, inclusive homologação) serve apenas o OpenAPI em JSON:
`/v3/api-docs` e `/v3/api-docs/mock-chat-bot`, ambos exigindo JWT com permissão. O Swagger UI saiu do
artefato porque todo swagger-ui 5.x publicado até 2026-12-09 embute DOMPurify < 3.5.1 (CVE-2026-144292).
Para usar a UI na sua máquina:

```shell
./gradlew bootRun -PswaggerUi=true
# http://localhost:8080/swagger-ui.html (some o prefixo de context-path, se configurado)
```

A dependência entra só como `developmentOnly` e só com essa propriedade, então não vai para o bootJar nem
para o grafo de dependências enviado ao GitHub (dependency review / Dependabot).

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

### Trava de venda futura

As operações financeiras exigem Redis para coordenação entre instâncias. Para testes ou implantação
com uma única instância comprovada, `venda-futura.trava-local-permitida=true` permite a trava local
quando não existe bean Redis. O padrão é `false`, inclusive no profile de produção. Não habilite
esta opção em implantação com múltiplas instâncias.
