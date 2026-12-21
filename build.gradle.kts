import java.security.MessageDigest
import java.util.HexFormat

plugins {
	kotlin("jvm") version "1.9.25"
	kotlin("plugin.spring") version "1.9.25"
	kotlin("plugin.jpa") version "1.9.25"
	id("org.springframework.boot") version "3.5.7"
	id("io.spring.dependency-management") version "1.1.7"
}

group = "com.github.mihanizzm"
version = "0.0.1-SNAPSHOT"
description = "Web application for just-in-time statistics gathering in Ultimate Frisbee championships."

extra["spring-security.version"] = "6.5.11"
extra["spring-framework.version"] = "6.2.19"

java {
	toolchain {
		languageVersion = JavaLanguageVersion.of(21)
	}
}

configurations {
	compileOnly {
		extendsFrom(configurations.annotationProcessor.get())
	}
}

val matchEngineMavenRepo = providers.gradleProperty("matchEngineMavenRepo").orNull?.let { file(it) }
val matchEngineVersion = "0.6.1"
val matchEngineJvmSha256 = "4942aa9b21d4456620c92049e94a9b81f4f566ae14d8fdf133f56ea82cc5ac0d"
if (matchEngineMavenRepo != null) {
	val jar = matchEngineMavenRepo.resolve(
		"org/ultistats/ultistats-match-engine-jvm/$matchEngineVersion/ultistats-match-engine-jvm-$matchEngineVersion.jar"
	)
	val sha256 = jar.takeIf { it.isFile }?.readBytes()?.let {
		HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(it))
	}
	require(sha256 == matchEngineJvmSha256) {
		"matchEngineMavenRepo must point to the local Maven repository for the pinned Match Engine JVM package"
	}
}

repositories {
	if (matchEngineMavenRepo != null) {
		exclusiveContent {
			forRepository { maven { url = uri(matchEngineMavenRepo) } }
			filter { includeModule("org.ultistats", "ultistats-match-engine-jvm") }
		}
	}
	mavenCentral()
}

dependencies {
	if (matchEngineMavenRepo != null) {
		implementation("org.ultistats:ultistats-match-engine-jvm:$matchEngineVersion")
	}
	implementation("org.apache.commons:commons-csv:1.14.1")
	implementation("org.springframework.boot:spring-boot-starter-web")
	implementation("org.springframework.boot:spring-boot-starter-validation")
	implementation("org.springframework.boot:spring-boot-starter-data-jpa")
	implementation("org.springframework.boot:spring-boot-starter-security")
	implementation("org.bouncycastle:bcprov-jdk18on:1.86")
	implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
	implementation("org.jetbrains.kotlin:kotlin-reflect")
	implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:2.8.8")
	implementation("org.openapitools:jackson-databind-nullable:0.2.13")
	implementation("org.flywaydb:flyway-core")
	implementation("org.flywaydb:flyway-database-postgresql")
	runtimeOnly("org.postgresql:postgresql")
	compileOnly("org.projectlombok:lombok")
	annotationProcessor("org.projectlombok:lombok")
	implementation("io.sentry:sentry-spring-boot-starter-jakarta:8.62.0")
	implementation("io.sentry:sentry-logback:8.62.0")
	testImplementation("org.springframework.boot:spring-boot-starter-test")
	testImplementation("org.springframework.security:spring-security-test")
	testImplementation("com.networknt:json-schema-validator:1.5.9")
	testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
	testRuntimeOnly("com.h2database:h2")
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
	if (matchEngineMavenRepo != null) {
		sourceSets.named("main") { kotlin.srcDir("src/matchEngineShadow/kotlin") }
		sourceSets.named("test") { kotlin.srcDir("src/matchEngineShadowTest/kotlin") }
	}
	compilerOptions {
		freeCompilerArgs.addAll("-Xjsr305=strict")
	}
}

tasks.withType<Test> {
	inputs.property("matchEngine.shadowEnabled", providers.environmentVariable("ULTISTATS_MATCH_ENGINE_SHADOW_ENABLED").orElse("false"))
	systemProperty("matchEngine.onClasspath", matchEngineMavenRepo != null)
	if (matchEngineMavenRepo != null) systemProperty("matchEngine.expectedSha256", matchEngineJvmSha256)
	useJUnitPlatform()
	testLogging {
		exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
	}
}
