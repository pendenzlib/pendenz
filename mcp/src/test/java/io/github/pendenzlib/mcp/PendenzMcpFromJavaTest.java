package io.github.pendenzlib.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.pendenzlib.EnqueueOptions;
import io.github.pendenzlib.HoldOnEnqueueRule;
import io.github.pendenzlib.payload.PayloadCodec;
import io.github.pendenzlib.TaskResultConfig;
import io.github.pendenzlib.TaskResultVerdict;
import io.github.pendenzlib.TaskStatus;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.javaapi.PendenzJava;
import io.github.pendenzlib.mcp.testing.McpHttpClient;
import io.github.pendenzlib.mcp.testing.ToolAnswer;
import io.github.pendenzlib.schema.IdType;
import io.github.pendenzlib.TaskQuery;
import io.github.pendenzlib.TaskRecord;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** An MCP server built from Java over the Java facade, with a hand-written schema and codec. */
class PendenzMcpFromJavaTest {

    record Greeting(String name) {}

    /** A codec as a Java team without a serialization library would write one. */
    static final PayloadCodec<Greeting> CODEC = new PayloadCodec<>() {
        private final Pattern name = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]*)\"");

        @Override
        public String encode(Greeting payload) {
            return "{\"name\":\"" + payload.name() + "\"}";
        }

        @Override
        public Greeting decode(String text) {
            Matcher matcher = name.matcher(text);
            if (!matcher.find()) {
                throw new IllegalArgumentException("not a greeting: " + text);
            }
            return new Greeting(matcher.group(1));
        }
    };

    static final TaskType<Greeting> GREET_TYPE = new TaskType<>("greet", CODEC);

    static final String SCHEMA = """
            {"type": "object", "properties": {"name": {"type": "string"}}, "required": ["name"]}
            """;

    @Test
    void enqueueTool_builtFromJava_storesTheTaskAsTheAgent() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder().inMemory().register(GREET_TYPE, (ctx, p) -> {}).build();
                PendenzMcp<Long> mcp = PendenzMcp.builder(pendenz.asKotlin(), IdType.BIGINT, "ticket-agent")
                        .tool(GREET_TYPE, "Greets a customer by name.", SCHEMA)
                        .build();
                McpHttpClient client = new McpHttpClient(mcp)) {

            // Act
            ToolAnswer answer = client.call("greet", "{\"payload\": {\"name\": \"Ada\"}}");

            // Assert
            assertThat(answer.isError()).isFalse();
            TaskRecord<Long> task = pendenz.find(Long.parseLong(answer.text("id"))).orElseThrow();
            assertThat(task.getStatus()).isEqualTo(TaskStatus.PENDING);
            assertThat(task.getCreatedBy()).isEqualTo("ticket-agent");
        }
    }

    @Test
    void enqueueTool_gateFromALambdaAnswersFalse_isAToolErrorAndStoresNothing() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder().inMemory().register(GREET_TYPE, (ctx, p) -> {}).build();
                PendenzMcp<Long> mcp = PendenzMcp.builder(pendenz.asKotlin(), IdType.BIGINT, "ticket-agent")
                        .tool(GREET_TYPE, "Greets a customer by name.", SCHEMA)
                        .enqueueGate(type -> !type.equals("greet"))
                        .build();
                McpHttpClient client = new McpHttpClient(mcp)) {

            // Act
            ToolAnswer answer = client.call("greet", "{\"payload\": {\"name\": \"Ada\"}}");

            // Assert
            assertThat(answer.isError()).isTrue();
            assertThat(answer.text("error")).contains("greet").contains("not accepted");
            assertThat(pendenz.readTasks(new TaskQuery())).isEmpty();
        }
    }

    @Test
    void createServlet_originNotAllowed_isRefusedWith403() {
        try (PendenzJava<Long> pendenz = PendenzJava.builder().inMemory().register(GREET_TYPE, (ctx, p) -> {}).build();
                PendenzMcp<Long> mcp = PendenzMcp.builder(pendenz.asKotlin(), IdType.BIGINT, "ticket-agent")
                        .tool(GREET_TYPE, "Greets a customer by name.", SCHEMA)
                        .build();
                McpHttpClient client =
                        new McpHttpClient(mcp.createServlet(McpHttpClient.ENDPOINT, List.of("https://ops.example.com")))) {

            // Act
            int status = client.initializeFrom("https://attacker.example");

            // Assert
            assertThat(status).isEqualTo(403);
        }
    }

    @Test
    void getTask_reasonTextFilterFromALambdaAndErrorTextFilterEverything_showsTheReasonTheRuleLetsThrough() {
        // Arrange
        TaskType<Greeting> vettedType = GREET_TYPE.toBuilder().holdOnEnqueueRule(HoldOnEnqueueRule.always("second pair of eyes")).build();
        try (PendenzJava<Long> pendenz = PendenzJava.builder().inMemory().register(vettedType, (ctx, p) -> {}).build();
                PendenzMcp<Long> mcp = PendenzMcp.builder(pendenz.asKotlin(), IdType.BIGINT, "ticket-agent")
                        .tool(vettedType, "Greets a customer by name.", SCHEMA)
                        .errorTextFilter(AgentErrorTextFilter.EVERYTHING)
                        .reasonTextFilter(task -> "held: " + task.getStatusReason())
                        .build();
                McpHttpClient client = new McpHttpClient(mcp)) {
            String id = client.call("greet", "{\"payload\": {\"name\": \"Ada\"}}").text("id");

            // Act
            ToolAnswer answer = client.call("get_task", "{\"id\": \"" + id + "\"}");

            // Assert
            assertThat(answer.text("reason")).isEqualTo("held: second pair of eyes");
        }
    }

    @Test
    void getTask_readableTypeWithBothFiltersFromLambdas_showsTheResultAndTheProvenanceTheyReturn() {
        // Arrange
        TaskResultConfig<Greeting, Greeting> resultConfig =
                new TaskResultConfig<>(CODEC, (payload, result) -> TaskResultVerdict.accept());
        try (PendenzJava<Long> pendenz = PendenzJava.builder().inMemory()
                        .register(GREET_TYPE, resultConfig, (ctx, p) -> {
                            ctx.addProvenance("rules", "2026-10");
                            return p;
                        })
                        .build();
                PendenzMcp<Long> mcp = PendenzMcp.builder(pendenz.asKotlin(), IdType.BIGINT, "ticket-agent")
                        .readableType(GREET_TYPE)
                        .resultFilter(task -> task.getStatus() == TaskStatus.SUCCEEDED ? "\"greeted\"" : null)
                        .provenanceFilter(task -> Map.of("version", task.getProvenance().get("rules")))
                        .build();
                McpHttpClient client = new McpHttpClient(mcp)) {
            EnqueueOptions<Long> asAgent = EnqueueOptions.<Long>builder().createdBy("ticket-agent").build();
            long id = pendenz.enqueue(GREET_TYPE, new Greeting("Ada"), asAgent);
            pendenz.runPending();

            // Act
            ToolAnswer answer = client.call("get_task", "{\"id\": \"" + id + "\"}");

            // Assert
            assertThat(answer.text("result")).isEqualTo("greeted");
            assertThat(answer.getBody().get("provenance")).hasToString("{\"version\":\"2026-10\"}");
        }
    }
}
