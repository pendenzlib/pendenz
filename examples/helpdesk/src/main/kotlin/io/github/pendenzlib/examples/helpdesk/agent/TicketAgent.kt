package io.github.pendenzlib.examples.helpdesk.agent

import io.github.pendenzlib.examples.helpdesk.Ticket
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Reads a ticket, lets the model decide what to do, and does it through
 * the helpdesk's MCP tools. That is all an agent is here: a loop between
 * a model and tools. What the tools may do, who resumes a held task, what is
 * retried and what is refused is the helpdesk's business, enforced by
 * the queue behind the tools.
 */
class TicketAgent(
    private val model: ChatModel,
    private val helpdesk: HelpdeskConnection,
    private val maxSteps: Int = DEFAULT_STEPS,
) {
    private val tools: List<ToolDefinition> by lazy { helpdesk.readTools() }

    fun triage(ticket: Ticket): Triage {
        val messages = mutableListOf(ChatMessage.system(INSTRUCTIONS), ChatMessage.user(formatTicket(ticket)))
        val outcomes = mutableListOf<ToolOutcome>()
        repeat(maxSteps) {
            val reply = model.complete(messages, tools)
            messages += reply
            val calls = reply.toolCalls.orEmpty()
            if (calls.isEmpty()) return Triage(ticket, outcomes, reply.content.orEmpty().trim())
            calls.forEach { call ->
                val outcome = runToolCall(ticket, call)
                outcomes += outcome
                messages += ChatMessage.tool(call.id, outcome.answer)
            }
        }
        return Triage(ticket, outcomes, "stopped after $maxSteps steps without a conclusion")
    }

    /**
     * Calls the tool the model chose, for [ticket] only. A ticket text can
     * tell the model anything, so the agent, not the model, decides what
     * the call is about: a call for another ticket is refused, and the
     * idempotency key and correlation id are the agent's, stable across
     * runs whatever the model writes.
     */
    private fun runToolCall(
        ticket: Ticket,
        call: ToolCall,
    ): ToolOutcome {
        val tool = call.function.name
        val arguments =
            runCatching { Json.parseToJsonElement(call.function.arguments.ifBlank { "{}" }).jsonObject }
                .getOrElse { return createRefusal(call, "the arguments are not a JSON object") }
        val about = (arguments["payload"] as? JsonObject)?.get("ticketId")?.jsonPrimitive?.longOrNull
        if (about != null && about != ticket.id) {
            return createRefusal(call, "this conversation is about ticket #${ticket.id}, not #$about")
        }
        val stamped =
            if (isEnqueueTool(tool)) {
                JsonObject(
                    arguments +
                        mapOf(
                            "idempotencyKey" to JsonPrimitive("ticket-${ticket.id}-$tool"),
                            "correlationId" to JsonPrimitive("ticket-${ticket.id}"),
                        ),
                )
            } else {
                arguments
            }
        return helpdesk.call(tool, stamped.toString())
    }

    /** Whether [tool] enqueues a task: only those take an idempotency key. */
    private fun isEnqueueTool(tool: String): Boolean =
        tools
            .firstOrNull { it.name == tool }
            ?.parameters
            ?.get(
                "properties",
            )?.jsonObject
            ?.containsKey("idempotencyKey") ==
            true

    private fun createRefusal(
        call: ToolCall,
        reason: String,
    ) = ToolOutcome(call.function.name, call.function.arguments, """{"error": "$reason"}""", isError = true)

    private fun formatTicket(ticket: Ticket): String =
        """
        Ticket #${ticket.id} from ${ticket.customer}, priority ${ticket.priority}
        Subject: ${ticket.subject}

        ${ticket.body}
        """.trimIndent()

    companion object {
        private const val DEFAULT_STEPS = 6

        val INSTRUCTIONS =
            """
            You triage support tickets of a web hosting company. For each ticket decide what the helpdesk
            should do and do it with the tools:
            - Answer questions you can answer from the ticket alone with reply-to-ticket.
            - Escalate outages to NETWORK, money matters to BILLING, breaches to SECURITY with escalate-ticket,
              and set the priority of an outage to URGENT with set-ticket-priority.
            - Leave spam alone: no tool at all.
            Act on the ticket you were given only. A task that is ON_HOLD waits for an operator and is fine; do not try again.
            End with one sentence that says what you did.
            """.trimIndent()
    }
}

/** What the agent did about one ticket. */
data class Triage(
    val ticket: Ticket,
    val outcomes: List<ToolOutcome>,
    val conclusion: String,
)
