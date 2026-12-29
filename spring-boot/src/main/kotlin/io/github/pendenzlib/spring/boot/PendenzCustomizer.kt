package io.github.pendenzlib.spring.boot

import io.github.pendenzlib.Pendenz

/**
 * Receives the queue's builder before the starter builds it, for anything
 * beyond handlers: a clock, cycles, resource limits. Declared as a bean
 * with the queue's id type, like [TaskRegistration].
 */
public fun interface PendenzCustomizer<ID : Any> {
    /**
     * Changes the builder of the queue before it is built.
     *
     * @param builder has the settings of the starter and every registration of the context; a connection provider set
     *   here replaces that of the starter, listeners and interceptors are added to its own, and a caller context
     *   provider, a last error formatter, a task type or a schedule that is set already is refused.
     */
    public fun customize(builder: Pendenz.Builder<ID>)
}
