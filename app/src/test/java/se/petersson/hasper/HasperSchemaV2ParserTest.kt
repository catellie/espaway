package se.petersson.hasper

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HasperSchemaV2ParserTest {
    @Test
    fun parsesProfileRoomsAndTranslatedNames() {
        val result = HasperSchemaV2Parser.parse(
            mapOf(
                "schema_version" to 2,
                "profile" to "compact",
                "profiles" to mapOf(
                    "compact" to mapOf(
                        "width" to 480,
                        "content_height" to 320,
                        "margin" to 8,
                        "columns" to 3,
                        "tile_height" to 48,
                        "font_scale" to 0.85,
                    ),
                ),
                "sections" to listOf("outside"),
                "section_names" to mapOf("outside" to "Ute"),
                "room_names" to mapOf("altan" to "Altan"),
                "control_names" to mapOf("awning" to "Markis"),
                "cover_actions" to mapOf("open" to "IN", "stop" to "STOPP", "close" to "UT"),
                "rooms" to listOf(
                    mapOf(
                        "key" to "altan",
                        "section" to "outside",
                        "temperature" to "sensor.altan_temperature",
                        "controls" to listOf(
                            mapOf(
                                "key" to "awning",
                                "type" to "cover",
                                "entity" to "cover.markis",
                            ),
                        ),
                    ),
                ),
            ),
        )

        assertTrue(result.warnings.isEmpty())
        val schema = assertNotNull(result.schema)
        assertEquals("compact", schema.profile.name)
        assertEquals(320, schema.profile.contentHeight)
        assertEquals("Ute", schema.sections.single().name)
        assertEquals("Altan", schema.rooms.single().name)
        assertEquals("Markis", schema.rooms.single().controls.single().name)
        assertEquals(HasperSchemaV2.CoverActions("IN", "STOPP", "UT"), schema.coverActions)
        assertEquals(HasperSchemaV2.ControlType.COVER, schema.rooms.single().controls.single().type)
    }

    @Test
    fun rejectsDuplicateRoomsAndMalformedControlsWithoutRejectingSchema() {
        val result = HasperSchemaV2Parser.parse(
            mapOf(
                "schema_version" to 2,
                "profile" to "comfortable",
                "profiles" to mapOf("comfortable" to emptyMap<String, Any>()),
                "sections" to listOf("upstairs"),
                "rooms" to listOf(
                    mapOf(
                        "key" to "bedroom",
                        "section" to "upstairs",
                        "controls" to listOf(mapOf("key" to "lamp", "type" to "light")),
                    ),
                    mapOf("key" to "bedroom", "section" to "upstairs"),
                ),
            ),
        )

        val schema = assertNotNull(result.schema)
        assertEquals(1, schema.rooms.size)
        assertTrue(schema.rooms.single().controls.isEmpty())
        assertTrue(result.warnings.any { it.contains("Invalid control") })
        assertTrue(result.warnings.any { it.contains("Duplicate room") })
    }

    @Test
    fun leavesLegacyConfigurationAlone() {
        val result = HasperSchemaV2Parser.parse(mapOf("display_strings" to mapOf("home" to "Home")))
        assertEquals(null, result.schema)
        assertTrue(result.warnings.isEmpty())
    }
}
