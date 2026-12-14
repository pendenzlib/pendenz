package io.github.pendenzlib

import java.time.Instant

internal fun Instant.isDue(now: Instant): Boolean = !isAfter(now)
