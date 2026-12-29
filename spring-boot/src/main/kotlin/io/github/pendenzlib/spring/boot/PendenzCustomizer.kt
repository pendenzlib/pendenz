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
     * @param builder has the settings of the starter and every registration of the context; a setting made here
     *   replaces that of the starter.
     */
    public fun customize(builder: Pendenz.Builder<ID>)
}
