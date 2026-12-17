package com.github.mihanizzm.ultistats.config

import com.github.mihanizzm.ultistats.auth.ingress.AuthOriginConfiguration
import com.github.mihanizzm.ultistats.controller.ANNOUNCEMENT_CANCEL_ENABLED_HEADER
import com.github.mihanizzm.ultistats.controller.ANNOUNCEMENT_START_ENABLED_HEADER
import com.github.mihanizzm.ultistats.controller.ANNOUNCEMENT_STATISTICS_HEADER
import com.github.mihanizzm.ultistats.controller.POSSESSION_CHANGE_ENABLED_HEADER
import com.github.mihanizzm.ultistats.controller.POINT_LINEUPS_HEADER
import com.github.mihanizzm.ultistats.controller.MATCH_ENGINE_MODE_HEADER
import com.github.mihanizzm.ultistats.controller.MATCH_ENGINE_VERSION_HEADER
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Bean
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.web.filter.CorsFilter
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.web.servlet.handler.HandlerMappingIntrospector
import com.github.mihanizzm.ultistats.auth.security.AuthCorsProcessor
import com.github.mihanizzm.ultistats.auth.security.AuthProblemWriter
import com.github.mihanizzm.ultistats.auth.security.AuthEntryClassifier
import com.github.mihanizzm.ultistats.auth.security.AuthSurfacePolicy
import org.springframework.web.servlet.config.annotation.CorsRegistry
import org.springframework.web.servlet.config.annotation.CorsRegistration
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

@Configuration
class WebConfig(
    private val storageProperties: StorageProperties,
    private val origins: AuthOriginConfiguration,
) : WebMvcConfigurer {
    override fun addCorsMappings(registry: CorsRegistry) {
        val exposed = arrayOf(ANNOUNCEMENT_START_ENABLED_HEADER, ANNOUNCEMENT_STATISTICS_HEADER,
            POSSESSION_CHANGE_ENABLED_HEADER, ANNOUNCEMENT_CANCEL_ENABLED_HEADER)
        registry.addMapping("/api/v2/matches/{matchId}/events").withApiCors()
            .exposedHeaders(*exposed, MATCH_ENGINE_MODE_HEADER, MATCH_ENGINE_VERSION_HEADER)
        registry.addMapping("/api/**").withApiCors().exposedHeaders(*exposed)
    }

    private fun CorsRegistration.withApiCors() =
        allowedOrigins(*origins.secureOrigins().toTypedArray())
            .allowCredentials(true)
            .allowedMethods("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
            .allowedHeaders(
                "Content-Type", "Accept", "X-CSRF-TOKEN", "X-UltiStats-Installation-Id", "X-UltiStats-Account-Id",
                "X-UltiStats-Session-Id", POINT_LINEUPS_HEADER, MATCH_ENGINE_VERSION_HEADER,
            )
            .maxAge(3600)

    // Spring Security uses this named filter instead of constructing its plaintext default.
    @Bean("corsFilter")
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    fun authCorsFilter(
        @Qualifier("mvcHandlerMappingIntrospector") source: HandlerMappingIntrospector,
        writer: AuthProblemWriter,
        classifiers: ObjectProvider<AuthEntryClassifier>,
        policies: ObjectProvider<AuthSurfacePolicy>,
    ): CorsFilter = CorsFilter(source).apply {
        setCorsProcessor(AuthCorsProcessor(writer, classifiers.ifAvailable, policies.ifAvailable))
    }

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    fun authCorsFilterRegistration(@Qualifier("corsFilter") filter: CorsFilter): FilterRegistrationBean<CorsFilter> =
        FilterRegistrationBean(filter).apply { isEnabled = false } // Security chain owns the only invocation.

    override fun addResourceHandlers(registry: ResourceHandlerRegistry) {
        registry
            .addResourceHandler("/uploads/**")
            .addResourceLocations(storageProperties.resourceLocation())
    }
}
