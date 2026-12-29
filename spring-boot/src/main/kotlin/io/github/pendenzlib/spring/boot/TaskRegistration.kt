package io.github.pendenzlib.spring.boot

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.ResultProducingTaskHandler
import io.github.pendenzlib.TaskHandler
import io.github.pendenzlib.TaskResultConfig
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.javaapi.BlockingTaskInterceptor
import io.github.pendenzlib.javaapi.JavaResultHandler
import io.github.pendenzlib.javaapi.JavaTaskHandler
import io.github.pendenzlib.javaapi.asResultHandler
import io.github.pendenzlib.javaapi.asTaskHandler
import kotlinx.coroutines.Dispatchers
import org.springframework.beans.factory.BeanFactory

/**
 * A task type and its handler, declared as a bean; the starter registers
 * every such bean on the queue. The type argument is the queue's id type,
 * so declare the bean's type with it:
 *
 * ```kotlin
 * @Bean
 * fun sendInvoiceHandler(mail: MailService): TaskRegistration<Long> =
 *     TaskRegistration.of(SEND_INVOICE_TYPE) { _, invoice -> mail.send(invoice) }
 * ```
 *
 * [of] takes Kotlin handlers, which suspend; [ofBlocking] takes handlers
 * written in Java, which run on `Dispatchers.IO`, enclosed on their thread
 * by the [BlockingTaskInterceptor] beans (ADR 0036).
 *
 * Each also takes the handler's bean type instead of an instance. The
 * registration then has no dependencies of its own, and the handler bean
 * is looked up when a task of the type first runs. Use it when the handler
 * depends on a bean that injects the queue: the queue is built from its
 * registrations, so a registration that needs such a bean closes a circle
 * (ADR 0025).
 *
 * ```kotlin
 * @Bean
 * fun sendInvoiceHandler(): TaskRegistration<Long> =
 *     TaskRegistration.of(SEND_INVOICE_TYPE, SendInvoiceHandler::class.java)
 * ```
 *
 * @property taskType the name of the registered task type.
 * @property handlerType the handler's bean type, when the handler is looked up on its first run; null for an instance.
 * @param register adds type and handler to the builder of the queue; the bean factory and the interceptors are for
 *   handlers that need them.
 */
public class TaskRegistration<ID : Any> private constructor(
    public val taskType: String,
    internal val handlerType: Class<*>?,
    private val register: (Pendenz.Builder<ID>, BeanFactory, List<BlockingTaskInterceptor<ID>>) -> Unit,
) {
    /** Registers the handler on [builder]; a blocking handler is enclosed by [interceptors], outermost first. */
    internal fun registerOn(
        builder: Pendenz.Builder<ID>,
        beanFactory: BeanFactory,
        interceptors: List<BlockingTaskInterceptor<ID>>,
    ) = register(builder, beanFactory, interceptors)

    override fun toString(): String = "TaskRegistration($taskType)"

    public companion object {
        /**
         * A Kotlin handler for [type].
         *
         * @param handler runs every task of the type, several at once.
         */
        @JvmStatic
        public fun <ID : Any, P : Any> of(
            type: TaskType<P>,
            handler: TaskHandler<ID, P>,
        ): TaskRegistration<ID> = TaskRegistration(type.name, null) { builder, _, _ -> builder.register(type, handler) }

        /**
         * A Kotlin handler for [type] that produces a result, stored and validated as [resultConfig] says.
         *
         * @param handler runs every task of the type, several at once, and returns the result.
         */
        @JvmStatic
        public fun <ID : Any, P : Any, R : Any> of(
            type: TaskType<P>,
            resultConfig: TaskResultConfig<P, R>,
            handler: ResultProducingTaskHandler<ID, P, R>,
        ): TaskRegistration<ID> =
            TaskRegistration(type.name, null) { builder, _, _ -> builder.register(type, resultConfig, handler) }

        /**
         * A blocking handler for [type], as Java code writes it.
         *
         * @param handler runs every task of the type, several at once on different threads.
         */
        @JvmStatic
        public fun <ID : Any, P : Any> ofBlocking(
            type: TaskType<P>,
            handler: JavaTaskHandler<ID, P>,
        ): TaskRegistration<ID> =
            TaskRegistration(type.name, null) { builder, _, interceptors ->
                builder.register(type, handler.asTaskHandler(Dispatchers.IO, interceptors))
            }

        /**
         * A blocking handler for [type] that produces a result, stored and validated as [resultConfig] says.
         *
         * @param handler runs every task of the type, several at once on different threads, and returns the result.
         */
        @JvmStatic
        public fun <ID : Any, P : Any, R : Any> ofBlocking(
            type: TaskType<P>,
            resultConfig: TaskResultConfig<P, R>,
            handler: JavaResultHandler<ID, P, R>,
        ): TaskRegistration<ID> =
            TaskRegistration(
                type.name,
                null,
            ) { builder, _, interceptors ->
                builder.register(type, resultConfig, handler.asResultHandler(Dispatchers.IO, interceptors))
            }

        /** The Kotlin handler bean of [handlerType] for [type], looked up when a task of the type first runs. */
        @JvmStatic
        public fun <ID : Any, P : Any> of(
            type: TaskType<P>,
            handlerType: Class<out TaskHandler<ID, P>>,
        ): TaskRegistration<ID> =
            TaskRegistration(type.name, handlerType) { builder, beanFactory, _ ->
                val handler = LazyBean(handlerType, beanFactory)
                builder.register(type) { context, payload -> handler.get().handle(context, payload) }
            }

        /**
         * Like [of] with a handler type, for a handler that produces a result.
         *
         * @param type the task type; each is registered once.
         * @param resultConfig how the result is stored and validated.
         * @param handlerType the class of the handler bean, of which the context has exactly one.
         */
        @JvmStatic
        public fun <ID : Any, P : Any, R : Any> of(
            type: TaskType<P>,
            resultConfig: TaskResultConfig<P, R>,
            handlerType: Class<out ResultProducingTaskHandler<ID, P, R>>,
        ): TaskRegistration<ID> =
            TaskRegistration(type.name, handlerType) { builder, beanFactory, _ ->
                val handler = LazyBean(handlerType, beanFactory)
                builder.register(type, resultConfig) { context, payload -> handler.get().handle(context, payload) }
            }

        /** The blocking handler bean of [handlerType] for [type], looked up when a task of the type first runs. */
        @JvmStatic
        public fun <ID : Any, P : Any> ofBlocking(
            type: TaskType<P>,
            handlerType: Class<out JavaTaskHandler<ID, P>>,
        ): TaskRegistration<ID> =
            TaskRegistration(type.name, handlerType) { builder, beanFactory, interceptors ->
                val handler = LazyBean(handlerType, beanFactory)
                val blocking = JavaTaskHandler<ID, P> { context, payload -> handler.get().handle(context, payload) }
                builder.register(type, blocking.asTaskHandler(Dispatchers.IO, interceptors))
            }

        /**
         * Like [ofBlocking] with a handler type, for a handler that produces a result.
         *
         * @param type the task type; each is registered once.
         * @param resultConfig how the result is stored and validated.
         * @param handlerType the class of the handler bean, of which the context has exactly one.
         */
        @JvmStatic
        public fun <ID : Any, P : Any, R : Any> ofBlocking(
            type: TaskType<P>,
            resultConfig: TaskResultConfig<P, R>,
            handlerType: Class<out JavaResultHandler<ID, P, R>>,
        ): TaskRegistration<ID> =
            TaskRegistration(type.name, handlerType) { builder, beanFactory, interceptors ->
                val handler = LazyBean(handlerType, beanFactory)
                val blocking =
                    JavaResultHandler<ID, P, R> {
                        context,
                        payload,
                        ->
                        handler.get().handle(context, payload)
                    }
                builder.register(type, resultConfig, blocking.asResultHandler(Dispatchers.IO, interceptors))
            }
    }
}

/**
 * A bean looked up on first use and kept; the starter checks at startup that exactly one exists.
 *
 * @param type the class the bean is looked up by.
 * @param beanFactory asked on the first use.
 */
private class LazyBean<T : Any>(
    private val type: Class<out T>,
    private val beanFactory: BeanFactory,
) {
    private val bean: T by lazy { beanFactory.getBean(type) }

    fun get(): T = bean
}
