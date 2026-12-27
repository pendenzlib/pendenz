# The names the checks do not reach

- Status: accepted
- Date: 2026-12-27

## Context

ADR 0070 and ADR 0071 decided how types, functions and values are
named. `NameRulesTest` checks a part of it, `CLAUDE.md` has the rules
in short, and the skills ask about names. Names against the rules are
still in the code, and new ones were added after the decision:

- `TaskStatusTransitionUtils.freeze(states)` makes a set unmodifiable.
  The name was chosen while ADR 0070 was implemented.
- `PollTracker.Polls`, a plural, and `PollTracker.createState`, which
  returns a `WorkerState`, came with ADR 0079 a week after ADR 0070 was
  accepted.
- `Worker.keepOrGiveBack` keeps claimed tasks or releases them; the
  name says neither of what nor when.
- `Due.kt` and `ForeignCancellation.kt` hold one function each and no
  type.
- `Products` and `Disruptions` in `examples/catalog` are plurals.

Five gaps let them through, read from the text of the ADRs and from
the test:

1. **Nested types are not checked.** ADR 0070 has a nested type read
   with its outer type, and `NameRulesTest` has a case that a nested type
   of one word gives no finding. `Backlog.Row` is read alone inside its
   file.
2. **The verb is not checked.** ADR 0070 rejected a test over the first
   word of a function because the five forms without a verb "cannot be
   told from a function without one by its name alone". The test reads
   the source text and knows where a function stands; it uses that
   already for companion objects.
3. **A file without a type has no rule.** ADR 0070 names files with one
   type and with several.
4. **`examples/` has no `NameRulesTest`.**
5. **A name that passes the test is seen by nobody in particular.** An
   internal or private name appears in no file that a review is certain
   to open, as a public one does in `*.api`.

### Measured before the decision

On 2026-12-27, on `main` at `57c41a2`, by a script that reads the main
sources as `NameRules` does; the numbers are counts of that script.

| Measured in the eight published modules | Count |
|---|---|
| names of types and functions, each qualified name once, without overrides | 1,371 |
| functions outside the five forms, overloads counted apart | 749 |
| different first words of these functions | 134 |
| nested types that are no `Builder` and no variant of their outer type | 38 |
| of these, of one word or with a last word on neither list | 30 |
| files that have the name of none of their types | 8 |
| of these, without any type | 5 |
| functions with `Or` in the name, `...OrNull` left out | 3 |

**Reading names blind.** A reader who sees the signatures alone,
without code, KDoc or this repository, was tried as a check. A
language model got the 1,429 lines of types and functions of the
published modules, in an empty directory and without tools, and was
asked which names it could not explain.

- It marked 193 lines. The six types and functions that had been
  reported as unclear before (`freeze`, `columns`, `createState`,
  `Repair`, `keepOrGiveBack`, `Backlog.Row`) were among the lines; it
  marked three of them: `freeze`, `Repair` and `keepOrGiveBack`.
- A second model read the same lines with the project's rules and the
  list of reported names in its context. It marked 297. Its hits on the
  six prove nothing. 146 names were marked by both.
- Wrong guesses showed more than the marks. For
  `TaskPromoter.keepAsideFrom` neither gave the meaning with
  certainty, and for `resolveLikePattern` one guessed a conversion of
  `*`; it doubles a backslash at the end.

One run each; how far a second run would agree was not measured.

**The new names, read the same way.** With the renames below applied to
the signatures, four such readers got the lines with a new name, 203
with overloads. They marked 26. Three marks came from the script, which
had mixed up nested types of the same name; read again with the right
names, these three were clear. Four names were changed for what the
readings showed. Three of the names chosen instead,
`PromotionRepairPass`, `WorkerPollState` and `resumeLaneAfterPause`, were
marked again: they say more than the names before and still need their
KDoc.

## Decision

The rules of ADR 0070 reach nested types, files without a type and
the examples, and the test checks the first word of a function. Every
name of a type or a function is listed in a file of the repository, so
that a new one is a line in a diff, and it is read blind before it is
added. The names found today are changed.

### Nested types

A nested type follows the rules of a top-level type: its last word is
on one of the two lists, and it has at least one word in front of it.
It is understood without its outer type, because the code inside the
file uses it without. Three kinds are excepted:

- `Builder`;
- a variant of its outer type, which extends or implements it:
  `Retention.Keep`, `TaskRunOutcome.Failed`;
- `TaskStatus.Kind` and `SchemaFinding.Severity`, two public enums that
  are named in the test.

This replaces the sentence "The rules hold for the two names together"
of ADR 0070 for every other nested type.

### Files

- **A file holds a type and has the name of one of its types**, the
  one the others serve.
- **A function that belongs to no type stands in an object ending in
  `Utils`**, the form ADR 0070 has for a group of functions. It is a
  member of that object, also when it is an extension. A function with
  callers in one file only stands in that file.
- A function at the top level is allowed in the file of the type it
  serves: `TaskType<P>.createNewTask` in `NewTaskDefinition.kt`.
- The file of a `main` function ends in `Main`.

Kotlin allows a file of functions alone, and its coding conventions
ask for a name that describes the content. This project takes one form
so that a helper is found by the name of an object, in Kotlin and in a
stack trace: today the class of `Due.kt` is `DueKt`.

### Functions

- **The first word is on a list of verbs**, which `NameRules` holds
  beside the two lists of last words. The five forms of ADR 0070 are
  left out by where a function stands or how it begins: a function of a
  class `Builder`, of a companion object, with `@Bean`, and one that
  begins with `to`, `as` or `on`. An override and `invoke` are left out
  too, and so are `PendenzJava.cycles()` and `resources()`, which stand
  for the properties of the same name. The list begins with the 106 first
  words that remain after the renames below, among them `allows`, `has`,
  `holds` and `keeps` of five yes/no functions. A new verb is added to
  the list and to the table of ADR 0070 with its meaning. The renames
  bring six: `acquire` takes a lock of the database, `assign` writes
  values into objects given, `escape` makes a text safe for a syntax,
  `notify` calls listeners, `sleep` waits for a time, `visit` walks a
  graph.
- **`Or` joins no two behaviours.** The only `Or` is `...OrNull`.
- **A function that returns SQL text begins with `create`**, as ADR 0070
  has it, and what follows names a piece of SQL, not the operation:
  `createMoveSql`, `createRestartFunction`. No test finds this.
- **`release` is said of a claim, `resume` of a hold, `expired` of a
  lock.** The three words are added to the words of the project in
  `docs/concepts.md`.
- **A function of a companion object that creates the type** reads as
  a phrase with the type: `CycleTaskDefinition.of`,
  `TaskType.withColumnPayload`. A noun that could be a part of the type
  is not used: `TaskType.columns` reads as the columns of a type. No
  test finds this.

### The list of names

Each published module gets a file `names/<module>.txt`, beside `api/`,
with one line per name, sorted: `PollTracker`,
`PollTracker.createWorkerState`. It holds the types and functions of
every visibility, without overrides, parameters and properties.
Overloads are one line.

`NameRulesTest` compares it with the sources and fails for a name that
is missing in the file and for a line that is no longer in the sources;
the message prints both. The Gradle task `namesDump` writes the file,
as `apiDump` does for the public API. The file is an input of the test
task, as `src/main/kotlin` is today: a merge that loses a line of it
changes no source, and the test would otherwise be taken from the cache.
The file proves that a name was seen in the diff, not that it is good.

### Reading blind

Before a commit adds lines to a list of names, the signatures of these
lines are read by a reader without context, who writes for each what it
is or does. A guess that differs from the code, and "cannot say", are
findings: the name is changed, or the commit message says why it stays.

The skill `name-review` describes how: a process of its own in an empty
directory, without tools and without the instructions of this
repository. An agent started inside a session is not a blind reader; it
has the context of the session, as the second reading above showed.
`adr-implement` and `implementation-review` call for this step.

This is a rule for whoever writes a change with an AI tool. It is no
part of the build, which stays free of a model and of the network.

### The examples

The four applications under `examples/` and their module `support` get
a `NameRulesTest` with the
rules for files, for the first word of a function and for the plural.
Verbs of an application, `bill` or `escalate`, stand in a list of the
example's own test.
The two lists of last words do not apply: `Invoice` and `Ticket` are
words of an application. A payload type may be a phrase with a verb,
`SendInvoice`, as the guide writes it. The examples get no list of
names.

### The names that change

Read from the code: every name a rule above finds, and every name one
of the two readings marked, held against its KDoc and its body. Owners
are given with their names of today. A function follows its type where
both change.

**Public types and functions**, 22 names:

| Today | New | Why |
|---|---|---|
| `TaskType.json` | `withJsonPayload` | noun; reads as a value, creates a type |
| `TaskType.columns` | `withColumnPayload` | noun; reads as the columns of a type, creates a type |
| `TaskResultConfig.json` | `forJson` | the same form |
| `PayloadMigrator.json` | `forJson` | the same form |
| `TaskRegistration.blocking` | `ofBlocking` | adjective alone; four overloads |
| `CycleSource.plan` | `createPlan` | returns a `CyclePlan`; elsewhere `plan` stores a cycle |
| `CycleService.resumeHeld` | `resumeHeldTasks` | held what |
| `CyclesJava.resumeHeld` | `resumeHeldTasks` | follows |
| `CycleStore.pausePlannedCycle` | `updatePausedMark` | with `paused = false` it ends the pause |
| `CycleStore.releaseLane` | `resumeLaneAfterPause` | `release` is the return of a claim; `resumeLane` of `TaskStore` resumes held tasks and records who did |
| `CycleStore.countLane` | `countTasksByStatus` | counts the tasks of a lane, not lanes |
| `CycleStore.runPlannedCycleStart` | `runExclusiveCycleStart` | says what the store adds: no other start in between |
| `CycleRecurrenceStore.lockEnabled` | `lockEnabledRecurrence` | reads as a flag |
| `CycleRecurrenceStore.readTypesToPlanFor` | `readTypesWithoutOpenCycle` | names the condition |
| `CycleRecurrenceStore.runPlanning` | `runExclusivePlanning` | as `runExclusiveCycleStart` |
| `TaskStore.adopt` | `wrapConnection` | leaves open who commits; the caller does |
| `TaskStore.release` | `releaseClaim` | a claim, not a hold |
| `ResourceLimitStore.lockClaims` | `acquireClaimLock` | does not lock claimed tasks |
| `PendenzProperties.Worker` | `WorkerProperties` | the name of a core type |
| `PendenzProperties.ScheduleSettings` | `ScheduleProperties` | last word on neither list |
| `PendenzProperties.Metrics` | `MetricsProperties` | as its siblings |
| `PendenzProperties.Health` | `HealthProperties` | the name of a type of Spring Boot |

**Public properties**, 7. ADR 0071 has a property that holds the
statement of a store function follow the name of the function:

| Today | New |
|---|---|
| `TaskSql.release` | `releaseClaim` |
| `CycleSql.pausePlannedCycle` | `updatePausedMark` |
| `CycleSql.releaseLane` | `resumeLaneAfterPause` |
| `CycleSql.countLane` | `countTasksByStatus` |
| `CycleRecurrenceSql.lockEnabled` | `lockEnabledRecurrence` |
| `CycleRecurrenceSql.readTypesToPlanFor` | `readTypesWithoutOpenCycle` |
| `ResourceLimitSql.lockClaims` | `acquireClaimLock` |

The setter of `TaskType.Builder` and the constructors stay.
`BlockingTaskInterceptor` and the other marks of the Java facade stay
with the decision ADR 0070 left open.

**Types that are not public**, 28 names:

| Today | New | Why |
|---|---|---|
| `Backlog.Row` | `BacklogCountRow` | row of what |
| `FailureLogLimiter.Step` | `StepLogState` | holds when a step was logged last |
| `Pendenz.Stored` | `EnqueuedTaskResult` | participle alone |
| `TaskRegistry.Registration` | `HandlerRegistration` | of what |
| `CycleStartReentryGuard.Start` | `StartingCycle` | the cycle a thread is starting |
| `CronSchedule.Field` | `CronFieldDefinition` | the range and names of one field |
| `PostgresOperatorDdlGenerator.Fragments` | `OperatorFunctionSql` | fragments of what |
| `PostgresSqlDialect.CycleStatements` | `CycleStatementSql` | plural |
| `PostgresSqlDialect.Statements` | `TaskStatementSql` | statements for what; plural |
| `InMemoryResourceRateStore.Start` | `ResourceStartRow` | the row of the start table |
| `ExpiredLockPass.Read` | `DecidedExpiredLock` | participle alone |
| `ExpiredLockRecorder.Failed` | `RecordedExpiredLock` | participle alone |
| `ExpiredLockRecorder.NextAttempt` | `NextAttemptPlan` | is the decision about an attempt, or that there is none |
| `PollTracker.Polls` | `WorkerPollState` | plural; `FairClaimStrategy` has a `PollState` |
| `PromotionPass` | `PromotionRepairPassFactory` | creates one object per poll; is not a pass |
| `PromotionPass.Repair` | `PromotionRepairPassRunner` | runs the passes behind one poll and bounds them |
| `PromotionPass.Pass` | `PromotionRepairPass` | the pass itself; `FailedPromotionPass` would read as a pass that failed |
| `TaskRunner.Heartbeat` | `HeartbeatState` | the job and two flags |
| `PostgresNotifyWorkerWakeUpStrategy.Waiter` | `WaitingWorker` | last word on neither list |
| `PendenzAutoConfiguration.BigintQueue` | `BigintQueueConfiguration` | a class of `@Bean` functions, not a queue |
| `PendenzAutoConfiguration.UuidQueue` | `UuidQueueConfiguration` | the same |
| `PendenzAutoConfiguration.Worker` | `WorkerConfiguration` | the name of a core type |
| `PendenzHealthConfiguration.Indicator` | `HealthIndicatorConfiguration` | configures the indicator |
| `PendenzMetricsConfiguration.Bigint` | `BigintMetricsConfiguration` | of what |
| `PendenzMetricsConfiguration.Uuid` | `UuidMetricsConfiguration` | of what |
| `PendenzMetricsConfiguration.Backlog` | `BacklogMetricsConfiguration` | the name of a core type |
| `ExposedType` | `ExposedTaskType` | type of what |
| `PromotionBoundException` | `PromotionLimitException` | a bound reads as "bound to"; ADR 0071 has `Limit` |

`PromotionRepairPassFactory`, `...Runner` and `PromotionRepairPass` say
what the three objects are: the first is held by the worker, the second
lives for one poll and bounds how many passes follow it, the third is
one pass. `ExpiredLockPass` beside it keeps its name.

**Functions that are not public**, 149 names:

| Today | New | Why |
|---|---|---|
| `TaskStatusTransitionUtils.freeze` | `toUnmodifiableSet` | says nothing about a set |
| `OperatorMoveUtils.freeze` | `toUnmodifiableSet` | the same function, written once |
| `PollTracker.createState` | `createWorkerState` | state of what |
| `PromotionPass.createRepair` | `createRunner` | follows its type |
| `PromotionPass.Repair.runAfterFailedPoll` | `runPass` | says when, not what |
| `PromotionPass.Pass.tryPromote` | `promoteWithinLimits` | three functions with one signature |
| `PromotionPass.Pass.write` | `promoteInTransaction` | three functions with one signature |
| `Worker.keepOrGiveBack` | `releaseClaimedTasks` | two behaviours, neither with its object; the caller asks whether the worker is stopping, and the function only releases |
| `Worker.claimLoop` | `runClaimLoop` | no verb |
| `Worker.pollOnce` | `pollWithRepeats` | repeats after a pass; `Once` says the opposite |
| `Worker.pollSafely` | `pollAndLogFailure` | safe against what |
| `TaskRunner.runSafely` | `runAndLogFailure` | safe against what; the word `CyclePass` uses |
| `TaskRunner.execute` | `runWithHeartbeat` | difference to `runSafely` |
| `TaskRunner.record` | `recordOutcome` | verb alone |
| `TaskRunner.report` | `reportOutcome` | verb alone |
| `RuntimeSettingSeeder.insertRecurrencesOrLog` | `insertRecurrencesAndLogFailure` | `Or` |
| `parseOrKeepText` | `toJsonElement` | `Or`; a text that is no JSON is a JSON string |
| `TaskContext.followUp` | `addFollowUp` | no verb |
| `OutcomeWriter.followUpEvents` | `createFollowUpEvents` | no verb |
| `OutcomeWriter.writeOnce` | `tryWrite` | one try, not "exactly once" |
| `OutcomeWriter.writeAll` | `writeInOneTransaction` | all of what |
| `OutcomeWriter.writeRowAlone` | `writeRowWithoutFollowUps` | alone, without what |
| `OutcomeWriter.finishWithAcceptedProvenance` | `finishDroppingRefusedProvenance` | hides the second write |
| `OutcomeWriter.createReplacementRun` | `createFallbackRun` | reads as a new run of the task |
| `createDeferralBehindBlock` | `createDeferralUntilBlockEnd` | both readers could not resolve it |
| `isFinishing` | `isFinalOutcome` | reads as "is about to finish" |
| `CompositeTaskListener.each` | `notifyEach` | no verb |
| `PayloadRow.required` | `getRequiredValue` | no verb |
| `PayloadRow.optional` | `findValue` | no verb; null when absent |
| `PostgresDdlGenerator.index` | `quoteIndexName` | no verb |
| `PostgresDdlGenerator.inStates` | `createStatusCondition` | no verb; returns SQL text |
| `payloadColumnsOf` | `resolvePayloadColumns` | no verb |
| `requireApartFromQueueColumns` | `requireNoQueueColumnNames` | "apart from" reads as "except" |
| `SqlIdentifierQuoter.fit` | `createIdentifier` | a prefix, a base and a suffix as one identifier of at most 63 bytes |
| `SqlIdentifierQuoter.utf8Bytes` | `calculateUtf8Size` | no verb |
| `SqlIdentifierQuoter.sha256` | `calculateSha256` | no verb |
| `sqlList` | `toSqlList` | no verb |
| `PostgresOperatorDdlGenerator.view` | `quoteViewName` | no verb |
| `PostgresOperatorDdlGenerator.taskFunctions` | `createTaskFunctions` | no verb |
| `PostgresOperatorDdlGenerator.cycleCancel` | `createCycleCancelFunction` | no verb |
| `PostgresOperatorDdlGenerator.Fragments.quotedFunction` | `quoteFunctionName` | no verb |
| `PostgresOperatorDdlGenerator.Fragments.restart` | `createRestartFunction` | restarts nothing; returns SQL text |
| `PostgresOperatorDdlGenerator.Fragments.restartInCycle` | `createRestartInCycleFunction` | the same |
| `PostgresOperatorDdlGenerator.Fragments.operatorFunctions` | `createCompleteAndCancelFunctions` | no verb; all four are for operators |
| `PostgresOperatorDdlGenerator.Fragments.holdFunctions` | `createHoldAndResumeFunctions` | no verb |
| `PostgresOperatorMoveSql.createReleaseClause` | `createResumeClause` | a hold, not a claim |
| `OperatorMoveUtils.resolveReleaseStatus` | `resolveResumeStatus` | a hold, not a claim |
| `PostgresSqlDialect.lockClaims` | `createClaimLockSql` | locks nothing; returns SQL text |
| `PostgresSqlDialect.lockSchedule` | `createScheduleLockSql` | the same |
| `PostgresSqlDialect.CycleStatements.insertTasksFromQuery` | `createInsertFromQuerySql` | the same |
| `PostgresSqlDialect.CycleStatements.searchCycles` | `createCycleSearchSql` | the same |
| `PostgresSqlDialect.Statements.claimFromGroup` | `createGroupClaimSql` | the same |
| `PostgresSqlDialect.Statements.search` | `createTaskSearchSql` | the same |
| `PostgresSqlDialect.Statements.move` | `createMoveSql` | the same |
| `PostgresSqlDialect.Statements.archiveFinished` | `createArchiveSql` | the same |
| `PostgresDueGroupSql.createStep` | `createNextGroupSql` | step of what |
| `PostgresDueGroupSql.createNames` | `createNameArraySql` | names of what |
| `JdbcTaskStore.record` | `readRecord` | reads a row; `record` writes |
| `JdbcTaskStore.settle` | `finishAttempt` | writes an outcome that keeps the attempt |
| `JdbcTaskStore.defer` | `finishWithoutAttempt` | writes an outcome that takes the attempt back |
| `JdbcTaskStore.setExpiredParameters` | `setRetentionParameters` | `expired` is said of a lock |
| `JdbcTaskInserter.matchReturnedRows` | `assignReturnedIds` | fills the ids of the inserted tasks |
| `JdbcTaskInserter.resolveTakenKey` | `resolveTakenIdempotencyKey` | which key |
| `JdbcTaskInserter.replaceWaiting` | `replaceWaitingTask` | waiting what |
| `InMemoryTaskStore.findExpired` | `findRowsPastRetention` | `expired` is said of a lock |
| `InMemoryTaskStore.findLimit` | `resolveLimit` | never null |
| `InMemoryTaskStore.mayRun` | `isWithinResourceLimit` | which condition |
| `InMemoryTaskStore.claimFor` | `claimForWorker` | ends in a preposition |
| `InMemoryTaskStore.formatForeignTransaction` | `formatForeignTransactionMessage` | returns a message |
| `InMemoryRow.settle` | `writeOutcome` | as the KDoc says |
| `promoteDue` | `promoteDueRows` | due what |
| `findExactText` | `findLiteralText` | the text a pattern without a wildcard stands for |
| `resolveLikePattern` | `escapeTrailingBackslash` | String to String; both readers guessed something else |
| `IdType.fromSequence` | `createFromSequence` | no verb |
| `requireRatePair` | `requireCompleteRate` | both or neither |
| `RegisteredSchedule.calculateLongestKeyLength` | `calculateLongestIdempotencyKeyLength` | which key |
| `RecurrenceCreatorUtils.createCreator` | `formatCreator` | a string, no factory |
| `SuccessorCreatorUtils.createCreator` | `formatCreator` | the same |
| `RecurrenceCreatorUtils.requireNotReserved` | `requireUnreservedPrefix` | what is reserved |
| `SuccessorCreatorUtils.requireNotReserved` | `requireUnreservedPrefix` | the same |
| `ScheduleCreatorUtils.requireNotReserved` | `requireUnreservedPrefix` | the same |
| `ReservedCreatorCheck.requireNone` | `requireNotReserved` | reads as "must be null" |
| `CycleSuccessorRuleCheck.follow` | `visitSuccessors` | verb alone; walks the rules from one type |
| `CycleTaskDefinition.requireOneResource` | `requireAtMostOneResource` | one, at least or at most |
| `CycleStartRequest.requireResourceOfQuery` | `requireDecidedResource` | which condition |
| `CyclePlanner.plan` | `createPlannedCycle` | returns a `NewCycle`, stores nothing |
| `CyclePlanner.change` | `createReplanRequest` | changes nothing |
| `CycleService.createPlan` | `createPlannedCycle` | returns a `NewCycle`, not a `CyclePlan` |
| `CycleService.move` | `moveCycle` | verb alone |
| `CyclePass.finish` | `finishCycles` | verb alone |
| `CyclePass.callOff` | `callOffSuccessors` | call off what |
| `CyclePass.startDue` | `startDueCycles` | due what |
| `MaintenancePass.apply` | `applyRetention` | apply what |
| `MaintenancePass.sweep` | `removeInBatches` | sweep what |
| `MaintenancePass.deleteOldStarts` | `deleteOldResourceStarts` | starts of what |
| `ExpiredLockRecorder.failExpired` | `recordExpiredLocks` | reads as "the call fails" |
| `ExpiredLockRecorder.lockExpired` | `lockTasksWithExpiredLock` | reads as a state |
| `ExpiredLockRecorder.record` | `recordFailedAttempt` | verb alone |
| `ExpiredLockRecorder.runMarkingFailure` | `runWrappingFailure` | reads as "marks the task failed" |
| `ExpiredLockPass.recordNext` | `recordNextExpiredLock` | next what |
| `ExpiredLockPass.recordNameOnly` | `recordErrorClassOnly` | name of what |
| `TaskPromoter.keepAsideFrom` | `restartTimeAside` | both readers could not resolve it |
| `PollClaimContext.take` | `claimCounted` | verb alone |
| `PollResourceState.countClaim` | `addClaim` | `count` asks the database how many |
| `ResourceLimitTracker.countClaim` | `addClaim` | the same |
| `ResourceRateTracker.countClaim` | `addClaim` | the same |
| `ResourceRateTracker.getExhausted` | `getExhaustedResources` | exhausted what |
| `TaskRegistry.requireFits` | `requireSufficientLockTimeout` | fits what |
| `TaskRegistry.describe` | `formatLastError` | verb alone |
| `TaskInterceptorRunner.enter` | `callInterceptor` | enter what |
| `TaskInterceptorRunner.describe` | `formatInterceptorName` | verb alone |
| `BlockingTaskInterceptorRunner.enter` | `callInterceptor` | follows |
| `BlockingTaskInterceptorRunner.describe` | `formatInterceptorName` | follows |
| `RefusedWriteDetector.isAnswer` | `isDatabaseError` | answer of whom |
| `RefusedWriteDetector.hasState` | `hasSqlState` | a task has a state as well |
| `RefusedWriteDetector.findReportedFailure` | `resolveDatabaseFailure` | never null |
| `Pendenz.createDefinition` | `createTaskDefinition` | definition of what |
| `Pendenz.insertPermitted` | `insertWithoutChecks` | reads as if it checked |
| `Pendenz.runReported` | `runWithEvents` | reported what |
| `Pendenz.runReportedIn` | `runWithEventsOnConnection` | ends in a preposition |
| `QueueOperationRunner.runReported` | `runWithEvents` | reported what |
| `QueueOperationRunner.runReportedIn` | `runWithEventsOnConnection` | ends in a preposition |
| `Pendenz.Builder.requireTablesThatFit` | `requireDatabaseStoreForTables` | fit what |
| `runWithInterruptUnwrapped` | `runUnwrappingInterrupt` | unwrapped from what |
| `PostgresNotifyWorkerWakeUpStrategy.listen` | `listenUntilStopped` | a loop |
| `PostgresNotifyWorkerWakeUpStrategy.checkAlive` | `checkConnection` | alive what |
| `PostgresNotifyWorkerWakeUpStrategy.wake` | `wakeWaitingWorkers` | wake whom |
| `PostgresNotifyWorkerWakeUpStrategy.pause` | `sleepUnlessInterrupted` | pauses no worker |
| `PendenzMetrics.refreshBacklogLogged` | `refreshBacklogAndLogFailure` | logged what |
| `BacklogGaugeRegistrar.getCountGauge` | `getCountValue` | returns the number behind the gauge |
| `BacklogGaugeRegistrar.getOldestDueAtGauge` | `getOldestDueAtValue` | the same |
| `ScheduleGaugeRegistrar.register` | `registerGauges` | register what |
| `PendenzMcp.configure` | `configureServer` | configure what |
| `PendenzMcp.arguments` | `parseArguments` | no verb |
| `PendenzMcp.respond` | `toCallToolResult` | sends nothing |
| `PendenzMcp.Builder.createDecoder` | `createPayloadDecoder` | of what |
| `TaskToolFactory.toOwnKey` | `toActorKey` | whose own |
| `TaskToolFactory.decode` | `decodePayload` | verb alone |
| `TaskToolFactory.runRefusable` | `runRefusingInput` | refused by whom |
| `TaskToolFactory.runGuarded` | `runToolCall` | guarded against what |
| `createKeyPrefix` | `createIdempotencyKeyPrefix` | which key |
| `getMaxKeyLength` | `getMaxIdempotencyKeyLength` | which key |
| `SpringConnectionProvider.runJoined` | `runInActiveTransaction` | joined to what |
| `TransactionManagerCheck.findBoundDataSource` | `findManagedDataSource` | "bound" is said of a thread in Spring |
| `TransactionManagerCheck.resolveTarget` | `resolveTargetDataSource` | target of what |
| `PendenzQueueFactory.runExplainingCycles` | `runExplainingCircularDependencies` | a cycle is a group of tasks (ADR 0070) |
| `PendenzQueueFactory.findSingle` | `findSingleBean` | single what |
| `PendenzQueueFactory.findOfThisIdType` | `findBeansOfIdType` | find what |
| `ScheduleBeanRegistrar.explain` | `createExplainedFailure` | returns an exception |

The parameter `spec: NewTaskDefinition` becomes `definition` in its
three places; ADR 0070 chose `Definition` over `Spec`.

**Files**, 8:

| Today | New |
|---|---|
| `Due.kt` | removed; the one caller, `createNewTask`, compares itself |
| `ForeignCancellation.kt` | `CancellationUtils.kt`, called in nine places in seven files |
| `LikePattern.kt` | `LikePatternUtils.kt` |
| `Blocking.kt` (`core-java`) | `BlockingCallUtils.kt` |
| `ToolJson.kt` (`mcp`) | `ToolJsonUtils.kt` |
| `HandlerDecisions.kt` | `HandlerDecisionException.kt` with the four exceptions, `HandlerDecisionMapper.kt` with the rest |
| `InMemoryRows.kt` | `InMemoryRow.kt` and `InMemoryCycleRow.kt` |
| `CircularQueueDependency.kt` (`spring-boot`) | `CircularQueueDependencyException.kt` |

**Examples**:

| Today | New |
|---|---|
| `Products` | `ProductReader` |
| `Disruptions`, `Disruptions.ModelOverloaded` | `FaultInjectingCategorizer`, `ModelOverloadedException` |
| `Invoices` | `InvoiceService` |
| `Billed` | `BilledInvoice` |
| `Run`, `Operator` in `CatalogRun.kt` | `CatalogRunner`, `CatalogOperator`; the file `CatalogRunner.kt` |
| `LogEvents`, `UntilEnd` | `LoggingTaskListener`, `EndReportingInputStream` |
| `CatalogQueue.kt`, `Jdbc.kt` | `CatalogQueueFactory.kt`, `JdbcUtils.kt`, each with an object |
| `Mail.kt` | one file per type |
| `Main.kt` of `examples/demo` | `DemoMain.kt` |
| `catalogQueue`, `canonical` | `createCatalogQueue`, `resolveCategory` |
| `progress`, `done`, `active`, `accuracy` | `readProgress`, `countDone`, `countActive`, `readAccuracy` |
| `retries`, `summary` | `countRetries`, `formatSummary` |
| `DatabaseAccess.dataSource`, `dataSource` | `createDataSource` |
| `Helpdesk.pendenz`, `Helpdesk.mcp` | `createQueue`, `createMcpServer` |
| `TicketDesk.replies`, `tickets` | `readReplies`, `readTickets` |
| `settled`, `text` in `AgentMain.kt` | `awaitSettledTasks`, `getText` |
| `TicketAgent.act`, `enqueues`, `refused`, `describe` | `runToolCall`, `isEnqueueTool`, `createRefusal`, `formatTicket` |
| `InvoiceRepository.customerOf` | `readCustomer` |

`DatabaseAccess.environment`, `HelpdeskConnection.tools`,
`OpenAiCompatibleModel.message` and `InvoiceController.invalid` are
found by the rule as well; their names are chosen during the
implementation and recorded here.

### Read and left

Names one or both readings marked that stay, by reason:

- **Words of the project** that `docs/concepts.md` defines: `promote`,
  `TaskPromoter`, `move`, `OperatorMove`, `Pass` in `CyclePass` and
  `MaintenancePass`, `occurrence`, `lane`, `QueueOperation`,
  `callOffSuccessors`, `CalledOffCycle`. "Set aside" is explained in
  ADR 0050 and gets a line there.
- **Decided before**: the marks of the facade (`CyclesJava`,
  `JavaResultHandler`), `ResourceExclusion`, `NewCycle.started`, the
  `...CreatorUtils`.
- **The signature settles it**: `TaskListener` callbacks,
  `CycleStartResult.report(listener)`, `TaskStore.lockDueIds`,
  `HandlerDecisionMapper.isDeferrable`, `FailureLogLimiter.recordFailure`,
  `TaskType.encode` and `decode`.
- **The name of the thing outside**: `invoke`, `EnqueueGate`,
  `HandlerBeanCheck`, `requireNoDefaultTyping`.
- **No better name found**: `CyclePlan`, which one reading took for a
  start time; `EndedRun` beside `RecordedRunOutcome`;
  `InMemoryTaskStore.NoTransaction`; `ensureOpenOccurrence`.

A mark on a name not listed in this ADR was read and judged a matter of
one detail that the KDoc gives.

### What stays as it is

- Behaviour, statements, tables, columns, configuration keys, meters
  and tools. `pendenz.worker.*` binds to `WorkerProperties` through the
  property `worker`, whose name does not change.
- Properties, parameters and constants follow ADR 0071; apart from the
  seven above none changes. They are not in
  the list of names.
- Test names and test classes.
- Whether a name is good is judged by a reader. No check here would have
  found `createState`: it has a verb of the list, and the blind reading
  did not mark it. It would have been a line in the list of names.

### Tests

- `NameRulesTest`, cases in `core`:
  - a nested class of one word, one with a last word on neither list:
    one finding each; `Builder`, a variant of the outer type, `Kind` in
    `TaskStatus`: none;
  - a file with functions and no type: one finding; with a type and a
    function: none; a file with the name of none of its types: one;
  - a function whose first word is no verb of the list: one finding; the
    same in a companion object, in a `Builder`, with `@Bean`, as an
    override: none;
  - `keepOrGiveBack`: one finding; `getLongOrNull`: none;
  - a name missing in the list, a line without a name: one finding each;
    overloads: one line;
  - the sources of each published module and each example as they are:
    no finding.
- The existing case "nested type of one word - no finding" is removed.
- `apiCheck` differs in the 22 names and the 7 properties of the public
  tables and in nothing else. The tests of every module pass with no change but the names.

## Rejected alternatives

- **Rename what was reported and change no rule.** Nine places instead
  of about 200. Not taken: the 30 nested types show that the reported
  ones are a sample.
- **Rules without the list of names.** No extra file in a diff. Not
  taken: `createState` and `columns` pass every rule that can be
  checked, and the diff is then the only place where they are seen.
- **The list of names without the blind reading.** Not taken: whoever
  chose a name knows what it means and reads it with that knowledge.
- **The blind reading as the only check.** Not taken: it found three
  of six.
- **The blind reading in the CI.** It would need a key and the network,
  and its answer differs from run to run, so a build could fail without
  a change.
- **`<Type>Extensions.kt` for files of extension functions.** Common in
  Kotlin projects. Not taken: a second form beside `Utils`, and it fits
  only files whose functions have one receiver.
- **A rule of detekt.** Its rules know the syntax tree and need no
  parsing of text. Not taken: the rules would be a module of their own
  in the build, and `NameRules` holds the lists already.

## Consequences

- **An application** changes `TaskType.json` and `TaskType.columns`,
  the two functions nearly every setup calls, and with them the examples
  of every document. In this repository `TaskType.json` is written 386
  times and `TaskType.columns` 41 times.
- **A custom store** renames ten functions of the store interfaces. A
  store in Java without `@Override` on `runExclusiveCycleStart` or
  `runExclusivePlanning`, which have a default, compiles and is no longer
  called there; the changelog says so. Derived from the language.
- **A custom dialect** that calls a constructor of one of the four SQL
  types with named arguments, or reads one of their properties, renames
  seven of them. Positional calls compile unchanged.
- **The metadata of the starter**: `spring-configuration-metadata.json` is
  written by hand and names the classes of `PendenzProperties`. Four of
  them change there as well. The keys stay. `PendenzPropertiesMetadataTest`
  does not compare the class names; it gets a case for them.
- **Bean names of the starter**: Spring names a nested configuration
  class after the class, so the internal names of seven beans change.
  Derived, not tried. The `@Bean` functions keep theirs.
- **An operator** sees no change: none of the renamed types has a logger
  of its own. Read from the sources.
- **Every change that adds a function** changes a list of names as
  well, and two branches that add names next to each other conflict in it.
- **The blind reading costs a call of a model** per change that adds
  names. All 1,429 lines at once took under ten minutes.
- **A new verb or last word** needs a change to the test and to ADR 0070.
- **Documents**: ADR 0070 gets notes at the rules this decision
  replaces; `CLAUDE.md`, section "Names"; `docs/concepts.md`; the skills
  `name-review`, `adr-implement`, `implementation-review`; the README
  and the guides follow the public names; `CHANGELOG.md` lists them.

## Decisions taken with the acceptance (2026-12-27)

The maintainer accepted the ADR with all of its proposals.

1. `TaskType.json` and `TaskType.columns` become `withJsonPayload` and
   `withColumnPayload`. Not taken: only `columns` changes, to
   `withColumns`; both stay, as an exception.
2. The names of nested types follow the rules of top-level types. Not
   taken: public nested types keep the reading with their outer type,
   and the four classes of `PendenzProperties` stay.
3. A function without a type stands in an object `...Utils`. Not taken:
   files of functions stay allowed, named `...Utils.kt` or
   `...Extensions.kt`.
4. The list of names holds every visibility. Not taken: internal names
   only, since `*.api` holds the public ones; private names, `freeze`
   and `keepOrGiveBack` among them, stay unseen then.
5. `namesDump` writes the list. Not taken: the lines are added by hand
   from the message of the test, which is slower and makes sure that
   each is read.
6. The blind reading is a step of the skills. Not taken: only on
   request, before a release.
7. The first words are checked against a list. Not taken: only `Or` and
   the nouns found today are checked.
8. The names in the tables for names that are not public are taken as
   listed, and one that turns out to be wrong during the implementation
   is changed and recorded here. Not taken: each is confirmed before.
9. The six new verbs `acquire`, `assign`, `escape`, `notify`, `sleep`
   and `visit` join the list. Not taken: the six functions keep to verbs
   already in use, such as `lock` for `acquire`.
10. The examples follow the rules without the lists of last words. Not
    taken: only the names reported today change.

## Noted during implementation (2026-12-27)

### Differences from the text

- **The file of a `main` function** may have the name of its type instead
  of ending in `Main`. `ShopApplication.kt` holds the application class of
  Spring Boot and its `main`, the form Spring Initializr writes.
- **A migration of Flyway** may be a plural: in `V2__operator_functions`
  the words behind the version describe the change.
- **Local functions and the members of an anonymous object** are neither
  checked for their first word nor listed. `visitSuccessors` is one, so
  `visit` is in the list of verbs without a line in the list of names.
- **A name that stands twice**, such as a private function of two files
  outside a type, is one line in the list, as overloads are. A second one
  shows in no diff of the list.
- The preposition alone, `during`, keeps its own message and is not
  reported a second time as a missing verb.

### Decided without asking

- `InMemoryRow.release`, which ends a hold, is `resumeRow`; it was not in
  the tables and is against the rule for `release` and `resume`.
- `toUnmodifiableSet` stood in two files. It is one function in
  `TaskStatusTransitionUtils`.
- Names in the examples that the tables leave open:
  `DatabaseAccess.environment` is `toEnvironment`, `HelpdeskConnection.tools`
  is `readTools`, `OpenAiCompatibleModel.message` is `createMessage`,
  `InvoiceController.invalid` is `handleInvalidInvoice`, `TicketDesk.open`
  is `readOpenTickets`, `DataSource.query` is `runQuery`, `forEachRow` is
  `visitRows`, `ChatCompletions` is `ChatCompletionClient` and
  `RunSettings` is `RunOptions`.
- The rules are in `NameRules`, the reader of declarations in
  `DeclaredNameReader` and the list in `NameList`, all test fixtures of the
  core. `namesDump` runs `NamesDumpMain` from there.
- The test of an example keeps its own verbs, between one and four each.

### Counter-check

Run on the sources before the renames, the new rules report 75 names in
the published modules and 59 in the examples, `freeze`, `keepOrGiveBack`,
`Repair`, `Backlog.Row`, `Due.kt`, `ForeignCancellation.kt`, `Products` and
`Disruptions` among them. As this ADR says, they do not report
`createState`. The case for the class names in the metadata fails with one
old name in the file.

### Found and not changed

- `formatForLog` stands in the core and in `pendenz-mcp`, which cannot see
  the internal one.
- ADRs that show code with the old names keep it. ADR 0013 and ADR 0041,
  which decided two of the renamed functions, have a note.

## Noted in the review of the implementation (2026-12-27)

The token by token comparison of the sources before and after the renames
shows, beside the names, only the changes of form named above. The lists of
names agree with the compiled classes, with one exception below.

### Fixed

- `Worker.promotionPass` kept its name when its type became
  `PromotionRepairPassFactory`. It is `promotionRepairPassFactory`, and the
  KDoc of the poll speaks of the pass.
- A nested type counted as a variant when the name of the outer type stood
  anywhere behind the colon, as in `Row : Comparable<Backlog>`. Only a
  supertype counts.
- A function whose receiver has parentheses, `(() -> Unit).runTwice()`, was
  not read, or read under another name. An annotation with nested
  parentheses hid the `@Bean` in front of it. No source had either.

- `./gradlew namesDump build` failed, since the tests read the file the task
  writes and no order was declared. The tests run after `namesDump` when
  both are asked for. Found by the general review of the diff.

### Decided with the review

- **A private function of a companion object** needs a verb. It creates the
  type for no caller. `JacksonPayloadCodec.defaultMapper` is
  `createDefaultMapper`.
- **The class `@file:JvmName` names** ends in `Utils` and is a line in the
  list of names. `JavaHandlers` is `JavaHandlerUtils`; the public name for
  Java was in no list, since no Kotlin declaration has it.
- **The message for an unknown first word** names `NameRules.VERBS`. Of the
  106 verbs, 70 have no line in the tables of ADR 0070; a new one gets one.

### Left

- `InMemoryRow.resumeRow`, which the blind reader marked twice: whether it
  ends a pause, a delay or a failure. `resume` is the word of the project
  for the end of a hold, and the class is internal.

The bean names of the nested configurations follow the classes, such as
`PendenzAutoConfiguration$WorkerConfiguration` behind the package. Tried
with a context of the starter on PostgreSQL.
