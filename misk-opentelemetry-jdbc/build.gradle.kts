import com.vanniktech.maven.publish.JavadocJar.Dokka
import com.vanniktech.maven.publish.KotlinJvm

plugins {
  id("org.jetbrains.kotlin.jvm")
  id("com.vanniktech.maven.publish.base")
}

dependencies {
  api(platform(libs.openTelemetryBom))
  api(project(":misk-inject"))

  implementation(libs.guice)
  implementation(libs.hikariCp)
  implementation(libs.jakartaInject)
  implementation(libs.openTelemetryApi)
  implementation(libs.openTelemetryHikari)
  implementation(project(":misk-jdbc"))
  implementation(project(":misk-opentelemetry"))

  testImplementation(libs.assertj)
  testImplementation(libs.junitApi)
  testImplementation(libs.kotlinTest)
  testImplementation(libs.openTelemetrySdk)
  testImplementation(libs.openTelemetrySdkTesting)
  testImplementation(libs.prometheusClient)
  testImplementation(project(":misk"))
  testImplementation(project(":wisp:wisp-deployment"))
  testRuntimeOnly(libs.hsqldb)
}

mavenPublishing {
  configure(
    KotlinJvm(javadocJar = Dokka("dokkaGeneratePublicationMarkdown"))
  )
}
