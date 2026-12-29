package io.github.pendenzlib.spring.boot

import org.springframework.beans.factory.ListableBeanFactory
import org.springframework.beans.factory.SmartInitializingSingleton

/**
 * Checks after all singletons that every handler named by its bean type
 * has exactly one bean, so a mistake fails startup and not the first run.
 *
 * @param beanFactory has the registrations, and the handler beans they name.
 */
internal class HandlerBeanCheck(
    private val beanFactory: ListableBeanFactory,
) : SmartInitializingSingleton {
    override fun afterSingletonsInstantiated() {
        beanFactory.getBeansOfType(TaskRegistration::class.java).forEach { (name, registration) ->
            val type = registration.handlerType ?: return@forEach
            val found = beanFactory.getBeanNamesForType(type)
            check(found.size == 1) {
                "the TaskRegistration bean '$name' names the handler type ${type.name} for the task type " +
                    "'${registration.taskType}', but there are ${found.size} beans of it ${found.toList()}; " +
                    "declare exactly one"
            }
        }
    }
}
