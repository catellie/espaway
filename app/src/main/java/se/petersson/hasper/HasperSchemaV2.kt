package se.petersson.hasper

data class HasperSchemaV2(
    val profile: DisplayProfile,
    val sections: List<RoomSection>,
    val rooms: List<Room>,
    val coverActions: CoverActions,
    val homeLabel: String,
    val menuLabel: String,
    val deviceLabels: DeviceLabels,
    val overview: Overview,
    val categoryPageSizes: Map<String, List<Int>>,
    val categoryLayouts: Map<String, CategoryLayout>,
) {
    data class CoverActions(val open: String, val stop: String, val close: String)

    data class DisplayProfile(
        val name: String,
        val width: Int,
        val contentHeight: Int,
        val margin: Int,
        val columns: Int,
        val tileHeight: Int,
        val fontScale: Float,
    )

    data class CategoryLayout(
        val columns: Int,
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val rowGap: Int,
        val iconX: Int,
        val valueX: Int,
        val valueY: Int,
        val valueWidth: Int,
    )

    data class RoomSection(val key: String, val name: String)

    data class DeviceLabels(
        val lights: String,
        val climate: String,
        val media: String,
        val security: String,
        val energy: String,
        val postbox: String,
        val alarm: String,
        val heating: String,
        val power: String,
        val average: String,
        val maximum: String,
        val price: String,
        val cost: String,
        val month: String,
        val hour: String,
        val consumption: String,
        val phases: String,
        val flap: String,
        val door: String,
        val scenes: String,
        val group: String,
    )

    data class Overview(
        val alarmEntity: String?,
        val energyPowerEntity: String?,
        val energyAverageEntity: String?,
        val energyMaximumEntity: String?,
        val energyPriceEntity: String?,
        val energyMonthEntity: String?,
        val energyHourEntity: String?,
        val energyConsumptionEntity: String?,
        val energyCostEntity: String?,
        val energyPhaseEntities: List<String>,
        val heatingEntity: String?,
        val postboxEntities: List<String>,
        val mediaEntities: List<String>,
    )

    data class Room(
        val key: String,
        val section: String,
        val name: String,
        val icon: String,
        val temperatureEntity: String?,
        val humidityEntity: String?,
        val presenceEntity: String?,
        val doorEntities: List<String>,
        val smokeEntities: List<String>,
        val controls: List<Control>,
        val media: List<Control>,
        val scenes: List<Scene>,
        val specials: List<Special>,
    )

    data class Control(
        val key: String,
        val type: ControlType,
        val name: String,
        val icon: String,
        val entity: String,
        val service: String?,
        val group: Boolean = false,
    )

    data class Special(
        val key: String,
        val name: String,
        val icon: String,
        val entities: List<String>,
        val typeHints: List<String>,
        val format: String?,
        val presentation: String?,
        val actionEntity: String?,
        val actionService: String?,
        val historyEntity: String? = null,
    )

    data class Scene(
        val key: String,
        val name: String,
        val entity: String,
        val role: String,
    )

    enum class ControlType {
        LIGHT,
        SWITCH,
        COVER,
        SCENE,
        MEDIA,
        CLIMATE,
        FAN;

        companion object {
            fun parse(value: String): ControlType? = entries.firstOrNull {
                it.name.equals(value, ignoreCase = true)
            }
        }
    }
}

data class SchemaParseResult(
    val schema: HasperSchemaV2?,
    val warnings: List<String>,
)

object HasperSchemaV2Parser {
    fun parse(config: Map<String, Any>): SchemaParseResult {
        if (config.int("schema_version") != 2) return SchemaParseResult(null, emptyList())

        val warnings = mutableListOf<String>()
        val profileName = config.string("profile") ?: "comfortable"
        val profiles = config.map("profiles")
        val rawProfile = profiles?.map(profileName)
        if (rawProfile == null) {
            return SchemaParseResult(null, listOf("Unknown schema v2 profile: $profileName"))
        }
        val profile = HasperSchemaV2.DisplayProfile(
            name = profileName,
            width = rawProfile.int("width") ?: 480,
            contentHeight = rawProfile.int("content_height") ?: 480,
            margin = rawProfile.int("margin") ?: 12,
            columns = rawProfile.int("columns")?.coerceAtLeast(1) ?: 2,
            tileHeight = rawProfile.int("tile_height") ?: 72,
            fontScale = rawProfile.float("font_scale") ?: 1f,
        )

        val roomNames = config.stringMap("room_names")
        val controlNames = config.stringMap("control_names")
        val sectionNames = config.stringMap("section_names")
        val sections = config.list("sections").mapNotNull { value ->
            val key = value.toString().trim()
            if (key.isEmpty()) null else HasperSchemaV2.RoomSection(key, sectionNames[key] ?: key)
        }

        val seenRoomKeys = mutableSetOf<String>()
        val rooms = config.list("rooms").mapNotNull { raw ->
            val room = raw.asStringMap() ?: return@mapNotNull null
            val key = room.string("key")
            if (key.isNullOrBlank()) {
                warnings += "Room without a key was ignored"
                return@mapNotNull null
            }
            if (!seenRoomKeys.add(key)) {
                warnings += "Duplicate room key ignored: $key"
                return@mapNotNull null
            }
            val section = room.string("section") ?: "other"
            val controls = parseControls(room.list("controls"), controlNames, key, warnings)
            val media = parseControls(room.list("media"), controlNames, key, warnings)
            val scenes = parseScenes(room.list("scenes"), key, warnings)
            val specials = parseSpecials(room.list("specials"), controlNames, key, warnings)
            HasperSchemaV2.Room(
                key = key,
                section = section,
                name = roomNames[key] ?: room.string("name") ?: key,
                icon = room.string("icon") ?: "\uF015",
                temperatureEntity = room.string("temperature"),
                humidityEntity = room.string("humidity"),
                presenceEntity = room.string("presence"),
                doorEntities = room.list("doors").map { it.toString() }.filter { it.isNotBlank() },
                smokeEntities = room.list("smoke").map { it.toString() }.filter { it.isNotBlank() },
                controls = controls,
                media = media,
                scenes = scenes,
                specials = specials,
            )
        }

        if (rooms.isEmpty()) warnings += "Schema v2 contains no valid rooms"
        val declaredSections = sections.map { it.key }.toSet()
        rooms.map { it.section }.filterNot { it in declaredSections }.distinct().forEach {
            warnings += "Room section is not declared: $it"
        }
        val coverActionNames = config.stringMap("cover_actions")
        val coverActions = HasperSchemaV2.CoverActions(
            open = coverActionNames["open"] ?: "Open",
            stop = coverActionNames["stop"] ?: "Stop",
            close = coverActionNames["close"] ?: "Close",
        )
        val displayStrings = config.stringMap("display_strings")
        val rawOverview = config.map("overview")
        val categoryPageSizes = config.map("category_page_sizes")
            ?.map(profileName)
            ?.mapValues { (_, value) ->
                when (value) {
                    is List<*> -> value.mapNotNull { (it as? Number)?.toInt() }.filter { it > 0 }
                    is Number -> listOf(value.toInt()).filter { it > 0 }
                    else -> emptyList()
                }
            }
            ?.filterValues { it.isNotEmpty() }
            .orEmpty()
        val categoryLayouts = config.map("category_layouts")
            ?.map(profileName)
            ?.mapNotNull { (key, value) ->
                val layout = value.asStringMap() ?: return@mapNotNull null
                key to HasperSchemaV2.CategoryLayout(
                    columns = layout.int("columns")?.coerceAtLeast(1) ?: 2,
                    x = layout.int("x") ?: 16,
                    y = layout.int("y") ?: 66,
                    width = layout.int("width") ?: 217,
                    height = layout.int("height") ?: 70,
                    rowGap = layout.int("row_gap") ?: 10,
                    iconX = layout.int("icon_x") ?: 14,
                    valueX = layout.int("value_x") ?: 52,
                    valueY = layout.int("value_y") ?: 36,
                    valueWidth = layout.int("value_width") ?: 150,
                )
            }
            ?.toMap()
            .orEmpty()
        return SchemaParseResult(
            HasperSchemaV2(
                profile = profile,
                sections = sections,
                rooms = rooms,
                coverActions = coverActions,
                homeLabel = displayStrings["home"] ?: "Home",
                menuLabel = displayStrings["menu"] ?: "Devices",
                deviceLabels = HasperSchemaV2.DeviceLabels(
                    lights = displayStrings["lights"] ?: "Lights",
                    climate = displayStrings["climate"] ?: "Climate",
                    media = displayStrings["media"] ?: "Media",
                    security = displayStrings["security"] ?: "Security",
                    energy = displayStrings["energy"] ?: "Energy",
                    postbox = displayStrings["postbox"] ?: "Postbox",
                    alarm = displayStrings["alarm"] ?: "Alarm",
                    heating = displayStrings["heating"] ?: "Heating",
                    power = displayStrings["power"] ?: "Power",
                    average = displayStrings["average"] ?: "Average",
                    maximum = displayStrings["maximum"] ?: "Maximum",
                    price = displayStrings["price"] ?: "Price",
                    cost = displayStrings["cost"] ?: "Cost",
                    month = displayStrings["month"] ?: "Month",
                    hour = displayStrings["hour"] ?: "This hour",
                    consumption = displayStrings["consumption"] ?: "Consumption",
                    phases = displayStrings["phases"] ?: "Phases",
                    flap = displayStrings["flap"] ?: "Flap",
                    door = displayStrings["door"] ?: "Door",
                    scenes = displayStrings["scenes"] ?: "Scenes",
                    group = displayStrings["group"] ?: "Group",
                ),
                overview = HasperSchemaV2.Overview(
                    alarmEntity = rawOverview?.string("alarm"),
                    energyPowerEntity = rawOverview?.string("energy_power"),
                    energyAverageEntity = rawOverview?.string("energy_average"),
                    energyMaximumEntity = rawOverview?.string("energy_maximum"),
                    energyPriceEntity = rawOverview?.string("energy_price"),
                    energyMonthEntity = rawOverview?.string("energy_month"),
                    energyHourEntity = rawOverview?.string("energy_hour"),
                    energyConsumptionEntity = rawOverview?.string("energy_consumption"),
                    energyCostEntity = rawOverview?.string("energy_cost"),
                    energyPhaseEntities = rawOverview?.list("energy_phases")?.map { it.toString() }?.filter { it.isNotBlank() }.orEmpty(),
                    heatingEntity = rawOverview?.string("heating"),
                    postboxEntities = rawOverview?.list("postbox")?.map { it.toString() }?.filter { it.isNotBlank() }.orEmpty(),
                    mediaEntities = rawOverview?.list("media")?.map { it.toString() }?.filter { it.isNotBlank() }.orEmpty(),
                ),
                categoryPageSizes = categoryPageSizes,
                categoryLayouts = categoryLayouts,
            ),
            warnings,
        )
    }

    private fun parseControls(
        values: List<Any>,
        names: Map<String, String>,
        roomKey: String,
        warnings: MutableList<String>,
    ): List<HasperSchemaV2.Control> = values.mapNotNull { raw ->
        val item = raw.asStringMap() ?: return@mapNotNull null
        val key = item.string("key")
        val type = item.string("type")?.let(HasperSchemaV2.ControlType::parse)
        val entity = item.string("entity")
        if (key.isNullOrBlank() || type == null || entity.isNullOrBlank()) {
            warnings += "Invalid control in room $roomKey"
            return@mapNotNull null
        }
        HasperSchemaV2.Control(
            key = key,
            type = type,
            name = names[key] ?: item.string("name") ?: key,
            icon = item.string("icon") ?: defaultIcon(type),
            entity = entity,
            service = item.string("service"),
            group = item["group"] as? Boolean ?: false,
        )
    }

    private fun parseSpecials(
        values: List<Any>,
        names: Map<String, String>,
        roomKey: String,
        warnings: MutableList<String>,
    ): List<HasperSchemaV2.Special> = values.mapNotNull { raw ->
        val item = raw.asStringMap() ?: return@mapNotNull null
        val key = item.string("key")
        val entities = item.list("entities").map { it.toString() }.filter { it.isNotBlank() }
        if (key.isNullOrBlank() || entities.isEmpty()) {
            warnings += "Invalid special in room $roomKey"
            return@mapNotNull null
        }
        HasperSchemaV2.Special(
            key = key,
            name = names[key] ?: item.string("name") ?: key,
            icon = item.string("icon") ?: "\uF05A",
            entities = entities,
            typeHints = item.list("type_hints").map { it.toString() },
            format = item.string("format"),
            presentation = item.string("presentation"),
            actionEntity = item.string("action_entity"),
            actionService = item.string("action_service"),
            historyEntity = item.string("history_entity"),
        )
    }

    private fun parseScenes(
        values: List<Any>,
        roomKey: String,
        warnings: MutableList<String>,
    ): List<HasperSchemaV2.Scene> = values.mapNotNull { raw ->
        val item = raw.asStringMap() ?: return@mapNotNull null
        val key = item.string("key")
        val entity = item.string("entity")
        if (key.isNullOrBlank() || entity.isNullOrBlank()) {
            warnings += "Invalid scene in room $roomKey"
            return@mapNotNull null
        }
        HasperSchemaV2.Scene(
            key = key,
            name = item.string("name") ?: key,
            entity = entity,
            role = item.string("role") ?: "off",
        )
    }

    private fun defaultIcon(type: HasperSchemaV2.ControlType): String = when (type) {
        HasperSchemaV2.ControlType.LIGHT -> "\uF0EB"
        HasperSchemaV2.ControlType.SWITCH -> "\uF1E6"
        HasperSchemaV2.ControlType.COVER -> "\uF550"
        HasperSchemaV2.ControlType.SCENE -> "\uF53F"
        HasperSchemaV2.ControlType.MEDIA -> "\uF028"
        HasperSchemaV2.ControlType.CLIMATE -> "\uF2C9"
        HasperSchemaV2.ControlType.FAN -> "\uF863"
    }

    private fun Any?.asStringMap(): Map<String, Any>? {
        val source = this as? Map<*, *> ?: return null
        return source.entries.mapNotNull { entry ->
            entry.value?.let { entry.key.toString() to it }
        }.toMap()
    }

    private fun Map<String, Any>.map(key: String): Map<String, Any>? = get(key).asStringMap()
    private fun Map<String, Any>.list(key: String): List<Any> = (get(key) as? List<*>)?.filterNotNull() ?: emptyList()
    private fun Map<String, Any>.string(key: String): String? = get(key)?.toString()
    private fun Map<String, Any>.int(key: String): Int? = (get(key) as? Number)?.toInt() ?: string(key)?.toIntOrNull()
    private fun Map<String, Any>.float(key: String): Float? = (get(key) as? Number)?.toFloat() ?: string(key)?.toFloatOrNull()
    private fun Map<String, Any>.stringMap(key: String): Map<String, String> =
        map(key)?.mapValues { it.value.toString() } ?: emptyMap()
}
