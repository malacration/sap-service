plugins {
	id("jacoco")
	id("org.springframework.boot") version "4.2.0"
	id("io.spring.dependency-management") version "1.1.7"
	id("org.owasp.dependencycheck") version "12.2.2"
	kotlin("jvm") version "2.4.21"
	kotlin("plugin.spring") version "2.4.21"
}

group = "br.andrew.sap"
version = if (project.hasProperty("version")) project.property("version") as String else "0.0.1-SNAPSHOT"

java {
	toolchain {
		languageVersion = JavaLanguageVersion.of(25)
	}
}


repositories {
	mavenCentral()
}

dependencyCheck {
	failBuildOnCVSS = 7.0f
	failOnError = true
	// CI runs dependencyCheckUpdate separately and analyzes with -PnvdAutoUpdate=false.
	autoUpdate = findProperty("nvdAutoUpdate")?.toString()?.toBoolean() ?: true
	skipTestGroups = false
	formats = listOf("HTML", "JSON")
	System.getenv("NVD_API_KEY")?.takeIf { it.isNotBlank() }?.let { nvd.apiKey = it }
}

dependencies {
	implementation("com.aventrix.jnanoid:jnanoid:2.0.0")

	implementation("org.springframework.boot:spring-boot-starter")
	implementation("org.springframework.boot:spring-boot-starter-webmvc"){
		exclude("commons-logging")
	}
    implementation("org.springframework.boot:spring-boot-starter-websocket")
	implementation("org.springframework.boot:spring-boot-starter-data-rest")
	implementation("org.springframework.boot:spring-boot-starter-security")
	implementation("org.springframework.boot:spring-boot-starter-cache")
	implementation("org.springframework.boot:spring-boot-starter-data-redis")
	implementation("org.springframework.boot:spring-boot-starter-mail")
	implementation("org.springframework.boot:spring-boot-starter-thymeleaf")
	// Boot 4: RestTemplateBuilder/RestClient auto-config moved to its own module.
	implementation("org.springframework.boot:spring-boot-starter-restclient")

	// springdoc 3.x e a linha compativel com Boot 4.
	// springdoc-openapi-ui 1.x (Boot 2) removido: nao era usado e duplicava swagger-ui.
	implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:3.2.1")

	implementation("io.jsonwebtoken:jjwt-api:0.12.7")
	implementation("io.jsonwebtoken:jjwt-impl:0.12.7")
	implementation("io.jsonwebtoken:jjwt-jackson:0.12.7")

	implementation("com.squareup.okhttp3:okhttp:4.12.0")

	//** Observability
	implementation("org.springframework.boot:spring-boot-starter-actuator")
	//implementation("org.springframework.boot:spring-boot-starter-log4j2")
	implementation("biz.paluch.logging:logstash-gelf:1.15.1")

	// Boot 4: a auto-config do tracing saiu do actuator para um modulo proprio (cria o brave.Tracer).
	implementation("org.springframework.boot:spring-boot-micrometer-tracing-brave")
	implementation("io.micrometer:micrometer-tracing-bridge-brave")
	implementation("com.github.ben-manes.caffeine:caffeine")


	// Jackson 3 (tools.jackson.*), versoes gerenciadas pelo BOM do Boot 4. java.time ja vem no databind 3.
	// As anotacoes continuam em com.fasterxml.jackson.annotation (jackson-annotations 2.x compartilhado).
	implementation("tools.jackson.core:jackson-databind")
	implementation("tools.jackson.module:jackson-module-kotlin")
	implementation("tools.jackson.dataformat:jackson-dataformat-yaml")
	implementation("org.jetbrains.kotlin:kotlin-reflect")

	implementation("org.jetbrains.kotlin:kotlin-stdlib")

	developmentOnly("org.springframework.boot:spring-boot-devtools")

	implementation("org.apache.commons:commons-lang3:3.20.0")
	implementation("org.apache.commons:commons-text:1.15.0")
	implementation("org.apache.tika:tika-core:3.3.3")
	implementation("org.apache.httpcomponents.client5:httpclient5")

	implementation("org.jetbrains.kotlinx:kotlinx-serialization-json-jvm:1.12.0")
	implementation("com.itextpdf:itext-core:8.0.5")
	implementation("com.itextpdf:html2pdf:5.0.5")



	testImplementation("org.springframework.boot:spring-boot-starter-test")

	testImplementation("org.mockito:mockito-core")
	testImplementation("org.mockito.kotlin:mockito-kotlin:5.4.0")


}


tasks.withType<Test> {
	useJUnitPlatform()
}

tasks.named("jacocoTestReport", JacocoReport::class) {
	dependsOn(tasks.withType<Test>())
	group = "Reporting"
	reports {
		html.required.set(true)
		xml.required.set(true)
		csv.required.set(false)
		html.outputLocation.set(layout.buildDirectory.dir("jacocoHtml"))
		xml.outputLocation.set(layout.buildDirectory.file("jacoco.xml"))
	}

	classDirectories.from(
		files(classDirectories.files.map {
			fileTree(it) {
				exclude(
					"**/*Test*.*",
					"**/*Controller*.*",
				)
			}
		})
	)
	executionData.from(layout.buildDirectory.file("jacoco/test.exec"))
}


kotlin {
	compilerOptions {
		freeCompilerArgs.addAll("-Xjsr305=strict")
	}
}


