package io.github.pendenzlib.jackson;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.pendenzlib.ExponentialBackoffRetryPolicy;
import io.github.pendenzlib.payload.PayloadMigrator;
import io.github.pendenzlib.TaskStatus;
import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.payload.UnsupportedPayloadVersionException;
import io.github.pendenzlib.javaapi.PendenzJava;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.jsontype.BasicPolymorphicTypeValidator;
import tools.jackson.databind.node.ArrayNode;

/** Written in Java on purpose: the module exists for teams that write their payloads in Java. */
class JacksonPayloadCodecTest {

    record SendInvoice(long invoiceId, String currency, LocalDate dueOn) {}

    @Nested
    class RoundTrip {
        @Test
        void codec_recordWithADate_encodesToJsonAndDecodesBack() {
            // Arrange
            JacksonPayloadCodec<SendInvoice> codec = JacksonPayloadCodec.of(SendInvoice.class);
            SendInvoice invoice = new SendInvoice(42, "EUR", LocalDate.of(2026, 11, 30));

            String text = codec.encode(invoice);

            // Assert
            assertThat(text).contains("\"invoiceId\":42").contains("2026-11-30");
            assertThat(codec.decode(text)).isEqualTo(invoice);
        }

        @Test
        void codec_genericListType_decodesTheElements() {
            // Arrange
            JacksonPayloadCodec<List<SendInvoice>> codec = JacksonPayloadCodec.of(new TypeReference<>() {});
            List<SendInvoice> batch = List.of(new SendInvoice(1, "EUR", LocalDate.of(2026, 1, 1)));

            List<SendInvoice> decoded = codec.decode(codec.encode(batch));

            assertThat(decoded).containsExactlyElementsOf(batch);
        }

        @Test
        void codec_ownMapper_isUsedForEncoding() {
            // Arrange
            JsonMapper mapper = JsonMapper.builder().enable(tools.jackson.databind.SerializationFeature.INDENT_OUTPUT).build();
            JacksonPayloadCodec<SendInvoice> codec = JacksonPayloadCodec.of(SendInvoice.class, mapper);

            String text = codec.encode(new SendInvoice(7, "CHF", LocalDate.of(2026, 2, 2)));

            assertThat(text).contains("\n");
        }
    }

    @Nested
    class Safety {
        @Test
        void of_mapperWithDefaultTyping_throwsIllegalArgumentException() {
            JsonMapper typing = JsonMapper.builder()
                    .activateDefaultTyping(BasicPolymorphicTypeValidator.builder().allowIfBaseType(Object.class).build())
                    .build();

            assertThatThrownBy(() -> JacksonPayloadCodec.of(SendInvoice.class, typing))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("default typing");
        }
    }

    @Nested
    class Upgrades {
        @Test
        void upgrade_storedVersionWithoutCurrency_addsTheFieldBeforeDecoding() {
            // Arrange
            PayloadMigrator addCurrency = JacksonPayloadMigratorFactory.createJsonMigrator(node -> node.put("currency", "EUR"));
            TaskType<SendInvoice> type = new TaskType<>(
                    "send-invoice", JacksonPayloadCodec.of(SendInvoice.class), new ExponentialBackoffRetryPolicy(), 2, Map.of(1, addCurrency));

            SendInvoice decoded = type.decode(Map.of("payload", "{\"invoiceId\":42,\"dueOn\":\"2026-11-30\"}"), 1);

            assertThat(decoded).isEqualTo(new SendInvoice(42, "EUR", LocalDate.of(2026, 11, 30)));
        }

        @Test
        void upgrade_storedVersionNewerThanTheType_throwsUnsupportedPayloadVersionException() {
            TaskType<SendInvoice> type = new TaskType<>("send-invoice", JacksonPayloadCodec.of(SendInvoice.class));

            assertThatThrownBy(() -> type.decode(Map.of("payload", "{}"), 2))
                    .isInstanceOf(UnsupportedPayloadVersionException.class);
        }

        @Test
        void upgrade_customColumn_rewritesThatColumnAndKeepsTheOthers() {
            // Arrange
            PayloadMigrator addCurrency = JacksonPayloadMigratorFactory.createJsonMigrator(
                    JsonMapper.builder().build(), "invoice", node -> node.put("currency", "EUR"));
            Map<String, Object> stored = Map.of("invoice", "{\"invoiceId\":42}", "customer", "Globex");

            Map<String, Object> upgraded = addCurrency.migrate(stored);

            // Assert
            assertThat(upgraded.get("invoice")).isEqualTo("{\"invoiceId\":42,\"currency\":\"EUR\"}");
            assertThat(upgraded.get("customer")).isEqualTo("Globex");
        }

        @Test
        void createJsonMigrator_arrayPayload_throwsIllegalArgumentException() {
            PayloadMigrator addCurrency = JacksonPayloadMigratorFactory.createJsonMigrator(node -> node.put("currency", "EUR"));

            assertThatThrownBy(() -> addCurrency.migrate(Map.of("payload", "[1, 2]")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("not a JSON object");
        }

        @Test
        void createNodeMigrator_arrayPayload_rewritesTheList() {
            // Arrange
            PayloadMigrator addInvoice = JacksonPayloadMigratorFactory.createNodeMigrator(node -> {
                ((ArrayNode) node).addObject().put("invoiceId", 43);
                return node;
            });

            Map<String, Object> upgraded = addInvoice.migrate(Map.of("payload", "[{\"invoiceId\":42}]"));

            assertThat(upgraded.get("payload")).isEqualTo("[{\"invoiceId\":42},{\"invoiceId\":43}]");
        }

        @Test
        void decode_upgradeStepFails_throwsUnsupportedPayloadVersionExceptionWithTheCause() {
            // Arrange
            PayloadMigrator addCurrency = JacksonPayloadMigratorFactory.createJsonMigrator(node -> node.put("currency", "EUR"));
            TaskType<SendInvoice> type = new TaskType<>(
                    "send-invoice", JacksonPayloadCodec.of(SendInvoice.class), new ExponentialBackoffRetryPolicy(), 2, Map.of(1, addCurrency));

            Throwable thrown = catchThrowable(() -> type.decode(Map.of("payload", "[1, 2]"), 1));

            // Assert
            assertThat(thrown).isInstanceOf(UnsupportedPayloadVersionException.class);
            assertThat(thrown.getCause()).hasMessageContaining("not a JSON object");
        }

        @Test
        void upgrade_columnMissing_throwsIllegalArgumentExceptionNamingIt() {
            PayloadMigrator addCurrency = JacksonPayloadMigratorFactory.createJsonMigrator(node -> node.put("currency", "EUR"));

            assertThatThrownBy(() -> addCurrency.migrate(Map.of("invoice", "{}")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("payload");
        }
    }

    @Nested
    class WithTheQueue {
        @Test
        void runPending_recordPayloadThroughTheJavaFacade_reachesTheHandlerDecoded() {
            // Arrange
            TaskType<SendInvoice> sendInvoiceType = new TaskType<>("send-invoice", JacksonPayloadCodec.of(SendInvoice.class));
            List<SendInvoice> sent = new CopyOnWriteArrayList<>();
            try (PendenzJava<Long> pendenz =
                    PendenzJava.builder().inMemory().register(sendInvoiceType, (ctx, p) -> sent.add(p)).build()) {
                SendInvoice invoice = new SendInvoice(42, "EUR", LocalDate.of(2026, 11, 30));
                Long id = pendenz.enqueue(sendInvoiceType, invoice);

                pendenz.runPending();

                // Assert
                assertThat(sent).containsExactly(invoice);
                assertThat(pendenz.find(id).orElseThrow().getStatus()).isEqualTo(TaskStatus.SUCCEEDED);
            }
        }
    }
}
