package se.petersson.hasper

class SemanticLayoutRenderer {
    fun render(schema: HasperSchemaV2): Set<String> {
        val entities = linkedSetOf<String>()
        createHome(schema, entities)
        schema.rooms.forEach { createRoomPage(schema, it, entities) }
        NativeBridge.layoutFinalize("page_home")
        return entities
    }

    private fun createHome(schema: HasperSchemaV2, entities: MutableSet<String>) {
        val profile = schema.profile
        NativeBridge.layoutCreatePage("page_home", BLACK)
        val page = NativeBridge.layoutGetPageHandle("page_home")
        label(page, "Home", WHITE, scaled(28, profile), 1, profile.margin, 8)

        val gap = 8
        val tileWidth = (profile.width - profile.margin * 2 - gap * (profile.columns - 1)) / profile.columns
        var row = 0
        schema.sections.forEach { section ->
            val rooms = schema.rooms.filter { it.section == section.key }
            if (rooms.isEmpty()) return@forEach
            val sectionY = 48 + row * (profile.tileHeight + gap)
            label(page, section.name, MUTED, scaled(14, profile), 1, profile.margin, sectionY)
            row++
            rooms.forEachIndexed { index, room ->
                val column = index % profile.columns
                if (index > 0 && column == 0) row++
                val x = profile.margin + column * (tileWidth + gap)
                val y = 48 + row * (profile.tileHeight + gap)
                val card = card(page, x, y, tileWidth, profile.tileHeight)
                NativeBridge.layoutSetPageNav(card, "page_room_${room.key}")
                label(card, room.icon, ACCENT, scaled(22, profile), 7, 10, 0)
                label(card, room.name, WHITE, scaled(14, profile), 1, 42, 8)
                room.temperatureEntity?.let { entity ->
                    val id = "home_temp_${room.key}"
                    widgetLabel(card, id, "-", MUTED, scaled(12, profile), 4, -8, -7)
                    NativeBridge.layoutBindEntityLabel(entity, id)
                    NativeBridge.layoutSetWidgetFormat(id, "%.1f°")
                    entities += entity
                }
                room.presenceEntity?.let { entities += it }
                room.doorEntities.forEach { entities += it }
            }
            row++
        }
    }

    private fun createRoomPage(
        schema: HasperSchemaV2,
        room: HasperSchemaV2.Room,
        entities: MutableSet<String>,
    ) {
        val profile = schema.profile
        val pageId = "page_room_${room.key}"
        NativeBridge.layoutCreatePage(pageId, BLACK)
        val page = NativeBridge.layoutGetPageHandle(pageId)
        val back = card(page, profile.margin, 8, 40, 40, 20)
        label(back, "<", ACCENT, scaled(20, profile), 9, 0, 0)
        NativeBridge.layoutSetPageNav(back, "page_home")
        label(page, room.name, WHITE, scaled(28, profile), 2, 0, 14)

        room.temperatureEntity?.let { entity ->
            val id = "room_temp_${room.key}"
            widgetLabel(page, id, "-", WHITE, scaled(24, profile), 2, 0, 52)
            NativeBridge.layoutBindEntityLabel(entity, id)
            NativeBridge.layoutSetWidgetFormat(id, "%.1f °C")
            entities += entity
        }

        val allControls = room.controls + room.media
        val columns = if (profile.name == "compact") 3 else 2
        val gap = 10
        val margin = profile.margin
        val width = (profile.width - margin * 2 - gap * (columns - 1)) / columns
        val height = if (profile.name == "compact") 54 else 66
        allControls.forEachIndexed { index, control ->
            val x = margin + (index % columns) * (width + gap)
            val y = 96 + (index / columns) * (height + gap)
            if (control.type == HasperSchemaV2.ControlType.COVER) {
                createCoverControls(page, control, x, y, width, height, profile, schema.coverActions, entities)
            } else {
                val card = card(page, x, y, width, height)
                label(card, control.icon, iconColor(control.type), scaled(20, profile), 7, 10, 0)
                label(card, control.name, WHITE, scaled(14, profile), 1, 42, 0)
                bindAction(card, control)
                if (control.type == HasperSchemaV2.ControlType.LIGHT) {
                    val id = "control_${room.key}_${control.key}"
                    NativeBridge.layoutSetWidgetId(card, id)
                    NativeBridge.layoutBindEntityButton(control.entity, id)
                    NativeBridge.layoutSetLightPopupAction(card, control.entity)
                }
                entities += control.entity
            }
        }
    }

    private fun createCoverControls(
        page: Long,
        control: HasperSchemaV2.Control,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        profile: HasperSchemaV2.DisplayProfile,
        actionNames: HasperSchemaV2.CoverActions,
        entities: MutableSet<String>,
    ) {
        val labels = listOf(actionNames.open, actionNames.stop, actionNames.close)
        val services = listOf("open_cover", "stop_cover", "close_cover")
        val gap = 4
        val buttonWidth = (width - gap * 2) / 3
        labels.forEachIndexed { index, text ->
            val button = card(page, x + index * (buttonWidth + gap), y, buttonWidth, height)
            label(button, text, WHITE, scaled(12, profile), 9, 0, 0)
            NativeBridge.layoutSetServiceAction(button, "cover", services[index], control.entity)
        }
        entities += control.entity
    }

    private fun bindAction(handle: Long, control: HasperSchemaV2.Control) {
        val domain = control.entity.substringBefore('.')
        val service = control.service ?: when (control.type) {
            HasperSchemaV2.ControlType.LIGHT,
            HasperSchemaV2.ControlType.SWITCH,
            HasperSchemaV2.ControlType.CLIMATE,
            HasperSchemaV2.ControlType.FAN -> "toggle"
            HasperSchemaV2.ControlType.SCENE -> "turn_on"
            HasperSchemaV2.ControlType.MEDIA -> "media_play_pause"
            HasperSchemaV2.ControlType.COVER -> "open_cover"
        }
        NativeBridge.layoutSetServiceAction(handle, domain, service, control.entity)
    }

    private fun card(parent: Long, x: Int, y: Int, width: Int, height: Int, radius: Int = 12): Long =
        NativeBridge.layoutCreateObj(parent, x, y, width, height, CARD, 255, radius, 0, BLACK, 0, 0)

    private fun label(parent: Long, text: String, color: Int, size: Int, align: Int, x: Int, y: Int): Long =
        NativeBridge.layoutCreateLabel(parent, text, color, size, align, x, y)

    private fun widgetLabel(
        parent: Long,
        id: String,
        text: String,
        color: Int,
        size: Int,
        align: Int,
        x: Int,
        y: Int,
    ): Long = label(parent, text, color, size, align, x, y).also { NativeBridge.layoutSetWidgetId(it, id) }

    private fun scaled(size: Int, profile: HasperSchemaV2.DisplayProfile): Int =
        (size * profile.fontScale).toInt().coerceAtLeast(10)

    private fun iconColor(type: HasperSchemaV2.ControlType): Int = when (type) {
        HasperSchemaV2.ControlType.LIGHT -> YELLOW
        HasperSchemaV2.ControlType.SCENE -> PURPLE
        HasperSchemaV2.ControlType.MEDIA -> BLUE
        HasperSchemaV2.ControlType.CLIMATE -> RED
        else -> MUTED
    }

    companion object {
        private const val BLACK = 0x000000
        private const val CARD = 0x1C1C1E
        private const val WHITE = 0xFFFFFF
        private const val MUTED = 0x8E8E93
        private const val ACCENT = 0x30D158
        private const val YELLOW = 0xFFD60A
        private const val PURPLE = 0xBF5AF2
        private const val BLUE = 0x5AC8FA
        private const val RED = 0xFF3B30
    }
}
