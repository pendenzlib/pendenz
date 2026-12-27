package io.github.pendenzlib.spring.boot

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.junit.jupiter.api.Test
import org.springframework.boot.configurationmetadata.ConfigurationMetadataProperty
import org.springframework.boot.configurationmetadata.ConfigurationMetadataRepositoryJsonBuilder
import org.springframework.boot.configurationmetadata.Deprecation
import org.springframework.boot.convert.ApplicationConversionService
import java.beans.Introspector

/**
 * The metadata IDEs read for completion of `pendenz.*` is written by hand;
 * these tests hold it to what `PendenzProperties` binds.
 */
class PendenzPropertiesMetadataTest {
    private val metadata: Map<String, ConfigurationMetadataProperty> =
        checkNotNull(javaClass.getResourceAsStream("/META-INF/spring-configuration-metadata.json")).use {
            ConfigurationMetadataRepositoryJsonBuilder.create(it).build().allProperties
        }

    /** Every property Spring can bind, with its default, found the way the binder finds them: by setters. */
    private val bound: Map<String, Any?> = properties("pendenz", PendenzProperties())

    private fun properties(
        prefix: String,
        bean: Any,
    ): Map<String, Any?> =
        Introspector
            .getBeanInfo(bean.javaClass, Any::class.java)
            .propertyDescriptors
            .flatMap { property ->
                val name = "$prefix.${kebab(property.name)}"
                val value = property.readMethod.invoke(bean)
                when {
                    property.writeMethod != null -> {
                        listOf(name to value)
                    }

                    // A map is one property; its keys are the application's, and the metadata gives no default.
                    value is Map<*, *> -> {
                        listOf(name to null)
                    }

                    value != null && value.javaClass.declaringClass == PendenzProperties::class.java -> {
                        properties(name, value).toList()
                    }

                    else -> {
                        emptyList()
                    }
                }
            }.toMap()

    private fun kebab(name: String): String = name.replace(Regex("([A-Z])")) { "-" + it.value.lowercase() }

    @Test
    fun `metadata - every bound property - is listed with a description, and nothing else is`() {
        // Act
        val listed = metadata.filterValues { !it.isDeprecated }.keys

        // Assert
        // The switch of the health component is a key of Boot, read by its condition and bound by no property
        assertThat(listed).containsExactlyInAnyOrderElementsOf(bound.keys + "management.health.pendenz.enabled")
        metadata.values.forEach { assertThat(it.description).describedAs(it.id).isNotBlank() }
    }

    @Test
    fun `metadata - key of an earlier version - is an error that names its replacement`() {
        // Act
        val replacements =
            metadata.values.filter { it.isDeprecated }.associate { property ->
                assertThat(property.deprecation.level).describedAs(property.id).isEqualTo(Deprecation.Level.ERROR)
                property.id to property.deprecation.replacement
            }

        // Assert
        assertThat(replacements).containsExactlyInAnyOrderEntriesOf(
            mapOf(
                "pendenz.table" to "pendenz.task-table",
                "pendenz.worker.notify" to "pendenz.worker.wake-up-strategy",
                "pendenz.worker.refused-write-retry" to "pendenz.worker.refused-write-retry-period",
            ),
        )
        assertThat(bound.keys).containsAll(replacements.values)
    }

    @Test
    fun `metadata - defaults - are the defaults of PendenzProperties`() {
        // Arrange
        val conversion = ApplicationConversionService.getSharedInstance()

        // Act
        val listed =
            bound.mapValues { (name, value) ->
                metadata[name]?.defaultValue?.let { conversion.convert(it, value?.javaClass ?: String::class.java) }
            }

        // Assert
        bound.forEach { (name, value) -> assertThat(listed[name]).describedAs(name).isEqualTo(value) }
    }

    @Test
    fun `metadata - id type - offers bigint and uuid as values`() {
        // Act
        val values =
            metadata
                .getValue("pendenz.id-type")
                .hints.valueHints
                .map { it.value }

        // Assert
        assertThat(values).containsExactly("bigint", "uuid")
    }

    @Test
    fun `metadata - wake-up strategy - offers poll and notify as values`() {
        // Act
        val values =
            metadata
                .getValue("pendenz.worker.wake-up-strategy")
                .hints.valueHints
                .map { it.value }

        // Assert
        assertThat(values).containsExactly("poll", "notify")
    }

    @Test
    fun `metadata - classes of this library it names - exist`() {
        // Arrange
        val text = checkNotNull(javaClass.getResource("/META-INF/spring-configuration-metadata.json")).readText()

        // Act
        val classNames = Regex("""io\.github\.pendenzlib[\w.$]*""").findAll(text).map { it.value }.toSet()

        // Assert
        assertThat(classNames).contains("io.github.pendenzlib.spring.boot.PendenzProperties\$WorkerProperties")
        assertThat(classNames).allSatisfy { name -> assertThatCode { Class.forName(name) }.doesNotThrowAnyException() }
    }
}
