package io.github.pendenzlib

/**
 * What a handler produced: the encoded result, if any, and the validator's verdict on it.
 *
 * @property result what the handler produced, encoded as JSON; null for a handler without a result.
 * @property verdict whether the validator accepts it; a handler without a result is always accepted.
 */
internal class ValidatedTaskResult(
    val result: String?,
    val verdict: TaskResultVerdict,
)
