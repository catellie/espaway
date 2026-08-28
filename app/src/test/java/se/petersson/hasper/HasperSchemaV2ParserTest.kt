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
                "category_layouts" to mapOf(
                    "compact" to mapOf(
                        "media" to mapOf(
                            "columns" to 1,
                            "x" to 16,
                            "y" to 52,
                            "width" to 448,
                            "height" to 36,
                            "row_gap" to 5,
                            "icon_x" to 14,
                            "value_x" to 52,
                            "value_y" to 9,
                            "value_width" to 378,
                        ),
                    ),
                ),
                "sections" to listOf("outside"),
                "section_names" to mapOf("outside" to "Ute"),
                "room_names" to mapOf("altan" to "Altan"),
                "control_names" to mapOf("awning" to "Markis"),
                "cover_actions" to mapOf("open" to "IN", "stop" to "STOPP", "close" to "UT"),
                "display_strings" to mapOf("home" to "Hem", "menu" to "Enheter", "scenes" to "Scener"),
                "overview" to mapOf(
                    "alarm" to "alarm_control_panel.home",
                    "energy_consumption" to "sensor.energy_today",
                    "media" to listOf("media_player.stereo"),
                ),
                "rooms" to listOf(
                    mapOf(
                        "key" to "altan",
                        "section" to "outside",
                        "temperature" to "sensor.altan_temperature",
                        "smoke" to listOf("binary_sensor.altan_smoke"),
                        "controls" to listOf(
                            mapOf(
                                "key" to "awning",
                                "type" to "cover",
                                "entity" to "cover.markis",
                            ),
                        ),
                        "specials" to listOf(
                            mapOf(
                                "key" to "pressure",
                                "name" to "Lufttryck",
                                "icon" to "P",
                                "entities" to listOf("sensor.altan_pressure"),
                                "type_hints" to listOf("pressure"),
                                "format" to "%.0f hPa",
                                "presentation" to "status",
                            ),
                        ),
                        "scenes" to listOf(
                            mapOf(
                                "key" to "patio_evening",
                                "name" to "Kväll",
                                "entity" to "scene.altan_kvall",
                                "role" to "on",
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
        assertEquals(1, schema.categoryLayouts.getValue("media").columns)
        assertEquals(378, schema.categoryLayouts.getValue("media").valueWidth)
        assertEquals("Hem", schema.homeLabel)
        assertEquals("Enheter", schema.menuLabel)
        assertEquals("Scener", schema.deviceLabels.scenes)
        assertEquals("Lights", schema.deviceLabels.lights)
        assertEquals("alarm_control_panel.home", schema.overview.alarmEntity)
        assertEquals("sensor.energy_today", schema.overview.energyConsumptionEntity)
        assertEquals(listOf("media_player.stereo"), schema.overview.mediaEntities)
        assertEquals("Ute", schema.sections.single().name)
        assertEquals("Altan", schema.rooms.single().name)
        assertEquals("Markis", schema.rooms.single().controls.single().name)
        assertEquals(HasperSchemaV2.CoverActions("IN", "STOPP", "UT"), schema.coverActions)
        assertEquals(HasperSchemaV2.ControlType.COVER, schema.rooms.single().controls.single().type)
        assertEquals(listOf("binary_sensor.altan_smoke"), schema.rooms.single().smokeEntities)
        assertEquals("Lufttryck", schema.rooms.single().specials.single().name)
        assertEquals(listOf("pressure"), schema.rooms.single().specials.single().typeHints)
        assertEquals("%.0f hPa", schema.rooms.single().specials.single().format)
        assertEquals("status", schema.rooms.single().specials.single().presentation)
        assertEquals("Kväll", schema.rooms.single().scenes.single().name)
        assertEquals("scene.altan_kvall", schema.rooms.single().scenes.single().entity)
        assertEquals("on", schema.rooms.single().scenes.single().role)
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
