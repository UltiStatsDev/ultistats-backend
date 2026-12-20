package com.github.mihanizzm.ultistats.offline.cli

import com.github.mihanizzm.ultistats.UltistatsApplication
import com.github.mihanizzm.ultistats.offline.key.OfflinePermitKeyCode
import com.github.mihanizzm.ultistats.offline.key.OfflinePermitKeyException
import org.springframework.beans.factory.support.BeanDefinitionRegistry
import org.springframework.boot.Banner
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.context.WebServerApplicationContext
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.scheduling.config.TaskManagementConfigUtils
import java.io.OutputStream
import java.io.PrintStream

/** Quiet, non-web operator process with no background scheduling or user Spring arguments. */
object OfflinePermitKeyEntrypoint {
    fun run(args: List<String>, output: PrintStream = System.out, error: PrintStream = System.err): Int {
        val command = try {
            OfflinePermitKeyCli.parse(args)
        } catch (problem: OfflinePermitKeyException) {
            return failure(problem.code, error)
        }

        val receipt = try {
            invoke(command)
        } catch (problem: OfflinePermitKeyException) {
            return failure(problem.code, error)
        } catch (_: Exception) {
            return failure(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_UNAVAILABLE, error)
        }
        output.println(receipt)
        return 0
    }

    private fun invoke(command: OfflinePermitKeyCommand): String {
        // This is a separate operator process. Do not mix startup/shutdown logs or exception
        // details with the machine-readable receipt; restore both streams before its output.
        val out = System.out
        val err = System.err
        val discard = PrintStream(OutputStream.nullOutputStream())
        try {
            System.setOut(discard)
            System.setErr(discard)
            return SpringApplicationBuilder(UltistatsApplication::class.java)
                .web(WebApplicationType.NONE).bannerMode(Banner.Mode.OFF).logStartupInfo(false).registerShutdownHook(false)
                .initializers(ApplicationContextInitializer<ConfigurableApplicationContext> { context ->
                    context.addBeanFactoryPostProcessor { factory ->
                        // @EnableScheduling belongs to the normal application, not this one-shot operator invocation.
                        check(factory is BeanDefinitionRegistry)
                        val beanName = TaskManagementConfigUtils.SCHEDULED_ANNOTATION_PROCESSOR_BEAN_NAME
                        if (factory.containsBeanDefinition(beanName)) factory.removeBeanDefinition(beanName)
                    }
                })
                .run("--spring.main.web-application-type=none", "--logging.level.root=OFF", "--sentry.dsn=")
                .use { context ->
                    check(context !is WebServerApplicationContext)
                    check(!context.containsBean(TaskManagementConfigUtils.SCHEDULED_ANNOTATION_PROCESSOR_BEAN_NAME))
                    context.getBean(OfflinePermitKeyCli::class.java).execute(command)
                }
        } finally {
            System.setOut(out)
            System.setErr(err)
            discard.close()
        }
    }

    private fun failure(code: OfflinePermitKeyCode, error: PrintStream): Int {
        error.println(code.name)
        return when (code) {
            OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_INVALID -> 2
            OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_CONFLICT -> 3
            OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_UNAVAILABLE -> 4
        }
    }
}
