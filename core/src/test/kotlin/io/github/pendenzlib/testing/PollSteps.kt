package io.github.pendenzlib.testing

import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.store.ClaimGroup
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.ExpiredLock
import io.github.pendenzlib.store.StoreClaimRequest
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import java.time.Instant

/** Claims as a worker with the default lock timeout would, for tests that do not look at the lock deadline. */
fun <ID : Any> TaskStore<ID>.claim(
    transaction: StoreTransaction,
    workerId: String,
    types: Collection<String>,
    limit: Int,
    now: Instant,
    lockedUntil: Instant = now.plus(WorkerOptions.DEFAULT_LOCK_TIMEOUT),
): List<ClaimedTask<ID>> = claim(transaction, types, limit, StoreClaimRequest(workerId, now, lockedUntil))

/** Claims from one group as a worker with the default lock timeout would. */
fun <ID : Any> TaskStore<ID>.claimFromGroup(
    transaction: StoreTransaction,
    workerId: String,
    group: ClaimGroup,
    limit: Int,
    now: Instant,
): List<ClaimedTask<ID>> =
    claimFromGroup(
        transaction,
        group,
        limit,
        StoreClaimRequest(workerId, now, now.plus(WorkerOptions.DEFAULT_LOCK_TIMEOUT)),
    )

/** The due groups as a worker would see them without resource limits. */
fun <ID : Any> TaskStore<ID>.readDueGroups(
    transaction: StoreTransaction,
    types: Collection<String>,
    now: Instant,
): List<ClaimGroup> = readDueGroups(transaction, types, StoreClaimRequest("test", now, now))

/** Promotes everything that is due, as the poll of a worker does batch by batch. */
fun <ID : Any> TaskStore<ID>.lockDueIdsAndPromote(
    transaction: StoreTransaction,
    now: Instant,
): Int = promote(transaction, lockDueIds(transaction, now, Int.MAX_VALUE, emptyList()), now)

/** The expired locks as a worker reads them that has set no row aside. */
fun <ID : Any> TaskStore<ID>.lockTasksWithExpiredLock(
    transaction: StoreTransaction,
    types: Collection<String>,
    now: Instant,
    limit: Int,
): List<ExpiredLock<ID>> = lockTasksWithExpiredLock(transaction, types, now, limit, emptyList())
