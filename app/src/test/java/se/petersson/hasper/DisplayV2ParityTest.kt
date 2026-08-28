package se.petersson.hasper

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

class DisplayV2ParityTest {
    private val schema by lazy { loadSchema() }
    private val manifest by lazy { SemanticLayoutRenderer().categoryManifest(schema) }
    private val visualSpec by lazy {
        YamlVisualSpec.from(
            loadRoot(),
            mapOf(
                "roboto_10" to 10,
                "roboto_12" to 12,
                "roboto_14" to 14,
                "roboto_18" to 18,
                "roboto_24" to 24,
                "roboto_28" to 28,
            ),
        )
    }

    @Test
    fun categoryInventoryMatchesDisplayV2() {
        assertEquals(listOf(8), schema.categoryPageSizes["lights"])
        assertEquals(listOf(7, 8), schema.categoryPageSizes["climate"])
        assertEquals(listOf(8), schema.categoryPageSizes["media"])
        assertEquals(
            mapOf("lights" to 38, "climate" to 17, "media" to 16, "security" to 8, "energy" to 8, "postbox" to 2),
            manifest.mapValues { it.value.size },
        )
        manifest.values.flatten().forEach { item ->
            assertTrue(item.name.isNotBlank())
            assertTrue(item.icon.isNotBlank())
            assertTrue(item.entities.isNotEmpty())
        }
    }

    @Test
    fun mediaIsFullWidthUniqueAndOrderedByRoom() {
        val media = assertNotNull(manifest["media"])
        assertTrue(media.all { it.fullWidth && it.actionable })
        assertEquals(
            listOf(
                "media_player.clock",
                "media_player.gastrum",
                "media_player.top_point",
                "media_player.entre",
                "media_player.nest",
                "media_player.tvn_i_koket_3",
                "media_player.pixel_tablet",
                "media_player.kok_point",
                "media_player.vardagsrum_2",
                "media_player.vardagsrum_home",
                "media_player.stereo",
                "media_player.bio",
                "media_player.kallare",
                "media_player.marantz_sr5015",
                "media_player.kontor_mini",
                "media_player.garage_point",
            ),
            media.map { it.entities.single() },
        )
        assertEquals(
            listOf("Clock", "Mini", "Top Point", "Entre", "Nest", "TV", "Pixel Tablet", "Kök Point", "TV", "Home", "Stereo", "Bio", "Källare", "Marantz", "Kontor Mini", "Garage Point"),
            media.map { it.name.substringAfter(" · ") },
        )
        assertEquals(2, media.count { it.icon == "" })
        assertEquals(1, media.count { it.icon == "" })
        assertEquals(1, media.count { it.icon == "" })
        assertEquals(2, media.count { it.icon == "" })
    }

    @Test
    fun mediaGeometryRemainsFullWidthForBothDisplayProfiles() {
        val renderer = SemanticLayoutRenderer()
        val comfortable = renderer.categoryTileGeometry(schema, "media", 7, null)
        assertEquals(listOf(16, 349, 448, 36), listOf(comfortable.x, comfortable.y, comfortable.width, comfortable.height))

        val compactSchema = schema.copy(
            profile = schema.profile.copy(name = "compact", contentHeight = 320),
            categoryLayouts = mapOf("media" to schema.categoryLayouts.getValue("media").copy(y = 52)),
        )
        val compact = renderer.categoryTileGeometry(compactSchema, "media", 5, null)
        assertEquals(listOf(16, 257, 448, 36), listOf(compact.x, compact.y, compact.width, compact.height))
        assertTrue(compact.y + compact.height <= compactSchema.profile.contentHeight)
    }

    @Test
    fun cinemaKeepsPrimaryAndSecondaryMediaRows() {
        val cinema = schema.rooms.single { it.key == "cinema" }
        assertEquals(
            listOf("media_player.bio", "media_player.kallare", "media_player.marantz_sr5015"),
            cinema.media.map { it.entity },
        )
        val yaml = assetFile().readText()
        assertTrue(yaml.contains("id(room_media_entity) = \"media_player.bio\""))
        assertTrue(yaml.contains("Källare · \" + media_detail(id(media_basement))"))
        assertTrue(yaml.contains("bad ? \"${'$'}{str_unavailable}\""))
    }

    @Test
    fun ordinaryClimateReadingsUseCombinedBlueTemperatureHumidityIcon() {
        val climate = assertNotNull(manifest["climate"])
        val bedroom = climate.single { "sensor.8003_temperature" in it.entities }
        assertEquals("󱪀", bedroom.icon)
        assertEquals(0x5AC8FA, bedroom.color)
    }

    @Test
    fun securityIncludesBothGarageDoorsAndSmokeAlarms() {
        val security = assertNotNull(manifest["security"])
        assertTrue(security.none { it.actionable })
        assertEquals(
            listOf(
                "alarm_control_panel.partition1",
                "binary_sensor.entredorr",
                "binary_sensor.vardagsrum_rokdetektor",
                "binary_sensor.sensor_3_contact",
                "binary_sensor.altandorr",
                "binary_sensor.kallardorr",
                "binary_sensor.10021217b7_2",
                "binary_sensor.overvaning_rokdetektor",
            ).sorted(),
            security.flatMap { it.entities }.sorted(),
        )
        assertEquals(3, security.count { it.outside })
    }

    @Test
    fun downloadableDisplayDefinesGarageEntitiesUsedByNativeLayout() {
        val yaml = assetFile().readText()
        assertTrue(yaml.contains("id: security_garage_door, entity_id: binary_sensor.10021217b7_2"))
        assertTrue(yaml.contains("id: state_neighbourhood_tire, entity_id: sensor.kvarterets_senaste_dack"))
        assertTrue(yaml.contains("id: state_neighbourhood_tire_count, entity_id: sensor.kvarterets_dack_senaste_timmen"))
        assertTrue(yaml.contains("id(room_garage_contact)"))
        assertFalse(yaml.contains("id(security_garage_contact)"))
    }

    @Test
    fun sharedShellUsesStableYamlIds() {
        val yaml = assetFile().readText()
        listOf(
            "home_title",
            "home_alarm_badge",
            "home_energy_badge",
            "home_postbox_badge",
            "home_menu_badge",
            "home_menu_label",
            "home_clock_badge",
            "home_section_upstairs",
            "home_section_ground_floor",
            "home_section_basement",
            "home_section_outside",
            "home_media_strip",
            "home_media_icon",
            "home_media_summary",
            "menu_back",
            "menu_back_label",
            "menu_title",
            "category_back",
            "category_back_label",
            "category_title",
            "room_back",
            "room_back_label",
            "room_title",
        ).forEach { id ->
            assertTrue(yaml.contains("id: $id"), "Missing stable YAML widget id: $id")
        }
    }

    @Test
    fun homeMediaStripUsesNestedYamlGeometryAndTypography() {
        val strip = assertNotNull(visualSpec.widget("home_media_strip"))
        assertEquals(listOf(10, 412, 446, 58), listOf(strip.absoluteX, strip.absoluteY, strip.width, strip.height))

        val icon = assertNotNull(visualSpec.widget("home_media_icon"))
        assertEquals(listOf(16, 24, 0x5AC8FA), listOf(icon.x, icon.fontSize, icon.textColor))

        val summary = assertNotNull(visualSpec.widget("home_media_summary"))
        assertEquals(listOf(54, 370, 14, 0x5AC8FA), listOf(summary.x, summary.width, summary.fontSize, summary.textColor))
    }

    @Test
    fun compactCategoriesRetainTheirCompleteEntitySets() {
        val energy = assertNotNull(manifest["energy"])
        assertEquals(10, energy.sumOf { it.entities.size })
        assertTrue(energy.none { it.actionable || it.fullWidth })

        val postbox = assertNotNull(manifest["postbox"])
        assertEquals(listOf("sensor.postladans_lucka", "sensor.postladans_dorr"), postbox.flatMap { it.entities })
        assertTrue(postbox.none { it.actionable || it.fullWidth })

        val climate = assertNotNull(manifest["climate"])
        assertEquals(17, climate.size)
        assertEquals(2, climate.count { it.actionable })
        assertEquals(3, climate.count { it.outside })

        val lights = assertNotNull(manifest["lights"])
        assertTrue(lights.all { it.actionable })
        assertEquals(4, lights.count { it.outside })
        assertEquals(10, lights.count { it.group })
        assertFalse(lights.any { it.fullWidth })
    }

    @Test
    fun roomInventoryMatchesDisplayV2() {
        val expected = listOf(
            "bedroom" to listOf(6, 1, 1, 0, 0, 0),
            "bathroom" to listOf(3, 1, 2, 2, 0, 0),
            "hall" to listOf(5, 1, 0, 1, 0, 1),
            "guestroom" to listOf(2, 1, 0, 0, 0, 0),
            "office" to listOf(3, 1, 2, 2, 0, 0),
            "kitchen" to listOf(5, 3, 2, 1, 0, 0),
            "foyer" to listOf(2, 0, 1, 1, 1, 0),
            "guest_wc" to listOf(2, 0, 1, 1, 0, 0),
            "entrance" to listOf(3, 1, 0, 0, 0, 0),
            "living" to listOf(5, 3, 1, 2, 0, 1),
            "cinema" to listOf(6, 3, 0, 0, 0, 0),
            "laundry" to listOf(3, 1, 0, 2, 0, 0),
            "hobby" to listOf(1, 0, 0, 0, 1, 0),
            "altan" to listOf(4, 0, 0, 0, 1, 0),
            "garage" to listOf(4, 1, 3, 0, 1, 0),
        )
        assertEquals(
            expected,
            schema.rooms.map { room ->
                room.key to listOf(
                    room.controls.size,
                    room.media.size,
                    room.specials.size,
                    room.scenes.size,
                    room.doorEntities.size,
                    room.smokeEntities.size,
                )
            },
        )
        assertEquals(listOf("ceiling_left", "hive", "ceiling_right"), schema.rooms.single { it.key == "living" }.controls.take(3).map { it.key })
        assertEquals(listOf("neighbourhood_tire", "garage_contact", "neighbourhood_tire_count"), schema.rooms.single { it.key == "garage" }.specials.map { it.key })
        assertEquals(
            "sensor.kvarterets_senaste_dackhandelser",
            schema.rooms.single { it.key == "garage" }.specials.single { it.key == "neighbourhood_tire" }.historyEntity,
        )
    }

    private fun loadSchema(): HasperSchemaV2 {
        val asset = assetFile()
        val lines = asset.readLines()
        val start = lines.indexOfFirst { it.trimStart() == "# hasper:" }
        val config = lines.drop(start + 1)
            .takeWhile { !it.trimStart().startsWith("# --- End Hasper") }
            .map { it.trimStart().removePrefix("#").removePrefix(" ") }
            .joinToString("\n")
        val yaml = Yaml(SafeConstructor(LoaderOptions()))
        val map = yaml.load<Map<String, Any>>(config)
        val result = HasperSchemaV2Parser.parse(map)
        assertTrue(result.warnings.isEmpty(), result.warnings.joinToString())
        return assertNotNull(result.schema)
    }

    private fun loadRoot(): Map<String, Any> =
        Yaml(SafeConstructor(LoaderOptions())).load(
            assetFile().readText()
                .replace(Regex("!lambda\\s+"), "")
                .replace(Regex("!secret\\s+"), ""),
        )

    private fun assetFile(): File =
        sequenceOf(
            File("src/main/assets/esp-display2.yaml"),
            File("app/src/main/assets/esp-display2.yaml"),
        ).first { it.isFile }
}
