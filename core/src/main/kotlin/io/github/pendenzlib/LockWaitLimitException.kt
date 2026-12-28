package io.github.pendenzlib

/**
 * Suppressed in an exception of the database whose transaction had lasted as long as a wait for a lock may
 * (ADR 0084). It is never thrown; [RefusedWriteDetector.isLockWaitError] looks for it.
 */
internal class LockWaitLimitException : RuntimeException("the wait for a lock reached the limit of the transaction")
