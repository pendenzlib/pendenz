package io.github.pendenzlib.spring.boot

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.connection.ConnectionProvider
import io.github.pendenzlib.javaapi.BlockingTaskInterceptor
import io.github.pendenzlib.listener.CallerContextProvider
import io.github.pendenzlib.listener.LastErrorFormatter
import io.github.pendenzlib.listener.TaskInterceptor
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.schema.TaskTable
import org.springframework.beans.BeansException
import org.springframework.beans.factory.ListableBeanFactory
import org.springframework.core.ResolvableType

/**
 * Builds the queue from the application's beans, for one id type; see ADR 0023.
 *
 * @param beanFactory has the registrations, listeners, interceptors and customizers.
 * @param idType the id type of the queue; a task table bean with another one is refused.
 * @param idClass the class of the ids, by which the beans of the queue are found through their type argument.
 * @param idTypeProperty the value of `pendenz.id-type`, named when a bean does not fit it.
 * @param scheduleSettings the values of `pendenz.schedules` by the name of the schedule.
 */
internal class PendenzQueueFactory<ID : Any>(
    private val beanFactory: ListableBeanFactory,
    private val idType: IdType<ID>,
    private val idClass: Class<ID>,
    private val idTypeProperty: PendenzProperties.IdType,
    private val scheduleSettings: Map<String, PendenzProperties.ScheduleProperties>,
) {
    @Suppress("UNCHECKED_CAST") // findBeansOfIdType returns only beans declared with this id type
    fun build(
        taskTable: TaskTable<*>,
        connections: ConnectionProvider,
    ): Pendenz<ID> {
        val builder = Pendenz.builder(castTableToIdType(taskTable)).connectionProvider(connections)
        lateinit var scheduleBeanRegistrar: ScheduleBeanRegistrar
        runExplainingCircularDependencies {
            findCallerContextProvider()?.let(builder::callerContextProvider)
            findLastErrorFormatter()?.let(builder::lastErrorFormatter)
            findBeansOfIdType(TaskListener::class.java).forEach { builder.listener(it as TaskListener<ID>) }
            findBeansOfIdType(TaskInterceptor::class.java).forEach { builder.interceptor(it as TaskInterceptor<ID>) }
            val blockingInterceptors =
                findBeansOfIdType(
                    BlockingTaskInterceptor::class.java,
                ) as List<BlockingTaskInterceptor<ID>>
            findBeansOfIdType(TaskRegistration::class.java).forEach {
                (it as TaskRegistration<ID>).registerOn(builder, beanFactory, blockingInterceptors)
            }
            scheduleBeanRegistrar = ScheduleBeanRegistrar(beanFactory, scheduleSettings).also { it.registerOn(builder) }
            findBeansOfIdType(
                PendenzCustomizer::class.java,
            ).forEach { (it as PendenzCustomizer<ID>).customize(builder) }
        }
        return try {
            builder.build()
        } catch (exception: IllegalArgumentException) {
            throw scheduleBeanRegistrar.createExplainedFailure(exception) ?: exception
        }
    }

    @Suppress("UNCHECKED_CAST") // the id type is compared right before
    private fun castTableToIdType(taskTable: TaskTable<*>): TaskTable<ID> {
        check(taskTable.idType == idType) {
            "the TaskTable bean $taskTable has the id type ${taskTable.idType}, but pendenz.id-type is " +
                "${idTypeProperty.name.lowercase()}; set the property to the table's id type"
        }
        return taskTable as TaskTable<ID>
    }

    /**
     * Collects the beans; a circle through the queue fails with an explanation of its own, not only Spring's
     * report on circular references.
     */
    private fun runExplainingCircularDependencies(collect: () -> Unit) {
        try {
            collect()
        } catch (exception: BeansException) {
            val queueBeans =
                QUEUE_BEAN_KINDS
                    .flatMap { kind -> beanFactory.getBeanNamesForType(kind).map { it to kind.simpleName } }
                    .toMap()
            throw CircularQueueDependencyException.from(exception, queueBeans) ?: exception
        }
    }

    private fun findCallerContextProvider(): CallerContextProvider? = findSingleBean(CallerContextProvider::class.java)

    private fun findLastErrorFormatter(): LastErrorFormatter? = findSingleBean(LastErrorFormatter::class.java)

    /** The one bean of [type], null when there is none; several fail startup, naming them. */
    private fun <T : Any> findSingleBean(type: Class<T>): T? {
        val names = beanFactory.getBeanNamesForType(type)
        check(names.size <= 1) {
            "found ${names.size} ${type.simpleName} beans ${names.toList()}; Pendenz uses one, " +
                "combine them into one bean"
        }
        return names.firstOrNull()?.let { beanFactory.getBean(it, type) }
    }

    private companion object {
        val QUEUE_BEAN_KINDS =
            listOf(
                CallerContextProvider::class.java,
                LastErrorFormatter::class.java,
                TaskListener::class.java,
                TaskInterceptor::class.java,
                BlockingTaskInterceptor::class.java,
                TaskRegistration::class.java,
                ScheduleRegistration::class.java,
                PendenzCustomizer::class.java,
            )
    }

    /**
     * The beans of [type] whose type argument is this queue's id type, in
     * their declared order. A bean declared for another id type fails
     * startup instead of being left out without a word.
     */
    private fun <T : Any> findBeansOfIdType(type: Class<T>): List<T> {
        val matching = beanFactory.getBeanNamesForType(ResolvableType.forClassWithGenerics(type, idClass))
        val foreign = beanFactory.getBeanNamesForType(type).filterNot { it in matching }
        check(foreign.isEmpty()) {
            "the ${type.simpleName} beans $foreign are declared for another id type than the queue's " +
                "${idTypeProperty.name.lowercase()}; declare them as ${type.simpleName}<${idClass.simpleName}>"
        }
        @Suppress("UNCHECKED_CAST") // matched by their declared type argument
        return beanFactory
            .getBeanProvider<T>(ResolvableType.forClassWithGenerics(type, idClass))
            .orderedStream()
            .toList() as List<T>
    }
}
