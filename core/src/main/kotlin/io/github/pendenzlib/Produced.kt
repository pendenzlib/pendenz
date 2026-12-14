package io.github.pendenzlib

/** What a handler produced: the encoded result, if any, and the validator's verdict on it. */
internal class Produced(
    val result: String?,
    val verdict: Verdict,
)
