# Documentation

| Page | What it answers |
|---|---|
| [`guide.md`](guide.md) | How do I declare a task type, create the table, check the schema against the queue, run tasks, handle failures and the stored error text, change a timeout at runtime, keep the errors of earlier attempts, set worker options, see whether the clocks of my instances agree, which isolation level the queue needs, wrap handlers, name the caller, enqueue in my transaction, enqueue many tasks at once, run a type over a dataset, use idempotency keys and retention, version payloads, read and steer tasks from code, tell why an operator action returned false, stop work for a while, bring a queue to rest before a migration, and remove Pendenz again? |
| [`upgrading.md`](upgrading.md) | What does a table that an earlier version created need before workers of this version run on it? |
| [`concepts.md`](concepts.md) | How does it work: status model, claiming, handlers that run twice for the same row, cycles, planned, successor and recurring cycles, chaining, recurring tasks, results, held tasks and permissions, resource limits and rates, decisions a handler reports, fairness, replaceable parts, agents, shutdown? |
| [`sql-recipes.md`](sql-recipes.md) | How do I enqueue, restart, complete, cancel, postpone and inspect tasks with SQL, find the transactions that hold back a vacuum, steer and plan cycles, recurrences, limits, rates, blocks, execution timeouts, pauses and schedules, and use the generated views and functions? |
| [`java.md`](java.md) | How does it read from Java, and without kotlinx-serialization? |
| [`spring.md`](spring.md) | How do I use it with Spring Boot or Spring? |
| [`metrics.md`](metrics.md) | How do I observe it, with or without Micrometer? |
| [`agents.md`](agents.md) | How does an AI agent use it through MCP? |
| [`examples.md`](examples.md) | How do I run the examples? |
| [`development.md`](development.md) | How do I build and test it, and how are library versions chosen? |
| [`releasing.md`](releasing.md) | What has to be done and checked for a release? |
| [`adr/`](adr) | Why is it built the way it is? |

The API reference is generated from the KDoc with `./gradlew dokkaGenerate`.
