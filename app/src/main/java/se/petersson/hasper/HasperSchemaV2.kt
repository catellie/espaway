package se.petersson.hasper

data class HasperSchemaV2(
    val profile: DisplayProfile,
    val sections: List<RoomSection>,
    val rooms: List<Room>,
    val coverActions: CoverActions,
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

    data class RoomSection(val key: String, val name: String)

    data class Room(
        val key: String,
        val section: String,
        val name: String,
        val icon: String,
        val temperatureEntity: String?,
        val humidityEntity: String?,
        val presenceEntity: String?,
        val doorEntities: List<String>,
        val controls: List<Control>,
        val media: List<Control>,
    )

    data class Control(
        val key: String,
        val type: ControlType,
        val name: String,
        val icon: String,
        val entity: String,
        val service: String?,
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
            HasperSchemaV2.Room(
                key = key,
                section = section,
                name = roomNames[key] ?: room.string("name") ?: key,
                icon = room.string("icon") ?: "\uF015",
                temperatureEntity = room.string("temperature"),
                humidityEntity = room.string("humidity"),
                presenceEntity = room.string("presence"),
                doorEntities = room.list("doors").map { it.toString() }.filter { it.isNotBlank() },
                controls = controls,
                media = media,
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
        return SchemaParseResult(HasperSchemaV2(profile, sections, rooms, coverActions), warnings)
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
