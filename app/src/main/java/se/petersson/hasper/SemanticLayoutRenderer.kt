package se.petersson.hasper

class SemanticLayoutRenderer {
    private var visualSpec = YamlVisualSpec.EMPTY

    internal data class CategoryManifestItem(
        val name: String,
        val entities: List<String>,
        val icon: String,
        val color: Int,
        val fullWidth: Boolean,
        val outside: Boolean,
        val actionable: Boolean,
        val group: Boolean,
    )

    internal fun categoryManifest(schema: HasperSchemaV2): Map<String, List<CategoryManifestItem>> =
        categoryDefinitions(schema).associate { category ->
            category.key to category.items.map { item ->
                CategoryManifestItem(
                    name = item.name,
                    entities = item.entities,
                    icon = item.icon,
                    color = item.color,
                    fullWidth = schema.categoryLayouts[category.key]?.columns == 1 || category.key == "media",
                    outside = item.outside,
                    actionable = item.control != null,
                    group = item.group,
                )
            }
        }

    internal fun render(schema: HasperSchemaV2, visualSpec: YamlVisualSpec = YamlVisualSpec.EMPTY): Set<String> {
        this.visualSpec = visualSpec
        val entities = linkedSetOf<String>()
        val categories = categoryDefinitions(schema)
        val tyreSpecial = schema.rooms.flatMap { it.specials }.firstOrNull { it.key == "neighbourhood_tire" }
        NativeBridge.layoutCreatePage("page_home", BLACK)
        NativeBridge.layoutCreatePage("page_menu", BLACK)
        if (tyreSpecial?.historyEntity != null) NativeBridge.layoutCreatePage("page_tire_history", BLACK)
        schema.rooms.forEach { NativeBridge.layoutCreatePage("page_room_${it.key}", BLACK) }
        schema.rooms.filter { it.scenes.isNotEmpty() }.forEach { room ->
            room.scenes.chunked(SCENE_PAGE_SIZE).forEachIndexed { index, _ ->
                val pageId = scenePageId(room, index)
                NativeBridge.layoutCreatePage(pageId, BLACK)
                NativeBridge.layoutSetPageSkip(pageId)
            }
        }
        categories.forEach { category ->
            categoryPages(schema, category).forEachIndexed { index, _ ->
                NativeBridge.layoutCreatePage(category.pageId(index), BLACK)
            }
        }
        createHome(schema, entities)
        createMenu(schema, categories, entities)
        tyreSpecial?.historyEntity?.let { createTireHistoryPage(schema, tyreSpecial, it, entities) }
        schema.rooms.forEach { createRoomPage(schema, it, entities) }
        schema.rooms.forEach { createRoomScenePages(schema, it, entities) }
        categories.forEach { createCategoryPages(schema, it, entities) }
        NativeBridge.layoutFinalize("page_home")
        return entities
    }

    private fun createHome(schema: HasperSchemaV2, entities: MutableSet<String>) {
        val profile = schema.profile
        val page = NativeBridge.layoutGetPageHandle("page_home")
        hintedPageLabel(page, schema.homeLabel, WHITE, 28, profile, visualSpec.widget("home_title"), 1, 16, 10)
        createOverviewBadges(page, schema, entities)

        val columns = 5
        val tileWidth = 86
        val tileHeight = 86
        val gap = 4
        val startX = (profile.width - columns * tileWidth - (columns - 1) * gap) / 2
        val sectionRows = listOf(76, 196, 316)
        val firstSections = schema.sections.take(2)
        firstSections.forEachIndexed { row, section ->
            hintedPageLabel(page, section.name, MUTED, 14, profile, visualSpec.widget("home_section_${section.key}"), 1, 16, sectionRows[row] - 20)
            schema.rooms.filter { it.section == section.key }.forEachIndexed { column, room ->
                val box = visualSpec.widget("home_icon_${room.key}")?.parent
                createHomeRoomCard(
                    page,
                    room,
                    box?.x ?: startX + column * (tileWidth + gap),
                    box?.y ?: sectionRows[row],
                    box?.width ?: tileWidth,
                    box?.height ?: tileHeight,
                    profile,
                    entities,
                )
            }
        }

        var bottomColumn = 0
        schema.sections.drop(2).forEach { section ->
            val rooms = schema.rooms.filter { it.section == section.key }
            if (rooms.isEmpty()) return@forEach
            hintedPageLabel(
                page,
                section.name,
                MUTED,
                14,
                profile,
                visualSpec.widget("home_section_${section.key}"),
                1,
                startX + bottomColumn * (tileWidth + gap) + 6,
                sectionRows[2] - 20,
            )
            rooms.forEach { room ->
                val box = visualSpec.widget("home_icon_${room.key}")?.parent
                createHomeRoomCard(
                    page,
                    room,
                    box?.x ?: startX + bottomColumn * (tileWidth + gap),
                    box?.y ?: sectionRows[2],
                    box?.width ?: tileWidth,
                    box?.height ?: tileHeight,
                    profile,
                    entities,
                )
                bottomColumn++
            }
        }

        if (schema.overview.mediaEntities.isNotEmpty()) {
            val stripHint = visualSpec.widget("home_media_strip")
            val strip = card(
                page,
                stripHint?.absoluteX ?: 10,
                stripHint?.absoluteY ?: profile.contentHeight - 48,
                stripHint?.width ?: 446,
                stripHint?.height ?: 40,
                radius = stripHint?.radius ?: 12,
                background = stripHint?.backgroundColor ?: CARD,
            )
            NativeBridge.layoutSetWidgetId(strip, "home_media_strip")
            NativeBridge.layoutSetHidden(strip)
            hintedIconLabel(strip, "\uF028", BLUE, 20, profile, visualSpec.widget("home_media_icon"), 7, 14, 0)
            val id = "lbl_home_np"
            val summaryHint = visualSpec.widget("home_media_summary")
            val summary = hintedWidgetLabel(strip, id, "", BLUE, 14, profile, summaryHint, 7, 48, 0)
            summaryHint?.width?.let { NativeBridge.layoutSetWidth(summary, it) }
            schema.overview.mediaEntities.forEach { entity ->
                NativeBridge.layoutBindEntityLabel(entity, id)
                NativeBridge.layoutSetEntityTypeHint(entity, "media_player")
                NativeBridge.layoutBindEntityActiveVisibility(entity, "home_media_strip")
                entities += entity
            }
        }
    }

    private fun createOverviewBadges(
        page: Long,
        schema: HasperSchemaV2,
        entities: MutableSet<String>,
    ) {
        val profile = schema.profile
        schema.overview.alarmEntity?.let { entity ->
            val badge = hintedPageCard(page, visualSpec.widget("home_alarm_badge"), profile, 76, 8, 92, 36)
            NativeBridge.layoutSetWidgetId(badge, "home_alarm_badge")
            NativeBridge.layoutSetHidden(badge)
            hintedIconWidgetLabel(badge, "home_alarm_icon", "\uF3ED", ACCENT, 18, profile, visualSpec.widget("home_alarm_icon"), 7, 10, 0)
            val id = "home_alarm_label"
            hintedWidgetLabel(badge, id, "-", ACCENT, 12, profile, visualSpec.widget(id), 8, -8, 0)
            NativeBridge.layoutBindEntityLabel(entity, id)
            NativeBridge.layoutSetEntityTypeHint(entity, "alarm")
            NativeBridge.layoutBindEntityActiveVisibility(entity, "home_alarm_badge")
            entities += entity
        }

        val energy = hintedPageCard(page, visualSpec.widget("home_energy_badge"), profile, 174, 8, 54, 36)
        NativeBridge.layoutSetClickable(energy)
        NativeBridge.layoutSetPageNav(energy, "page_category_energy_0")
        schema.overview.energyPowerEntity?.let { entity ->
            val id = "home_energy_power"
            hintedWidgetLabel(energy, id, "-", YELLOW, 12, profile, visualSpec.widget(id), 2, 0, 3)
            NativeBridge.layoutBindEntityLabel(entity, id)
            NativeBridge.layoutSetWidgetFormat(id, "%.0f W")
            entities += entity
        }
        schema.overview.energyCostEntity?.let { entity ->
            val id = "home_energy_cost"
            hintedWidgetLabel(energy, id, "-", MUTED, 12, profile, visualSpec.widget(id), 5, 0, -3)
            NativeBridge.layoutBindEntityLabel(entity, id)
            NativeBridge.layoutSetWidgetFormat(id, "%.0f kr")
            entities += entity
        }

        if (schema.overview.postboxEntities.isNotEmpty()) {
            val postbox = hintedPageCard(page, visualSpec.widget("home_postbox_badge"), profile, 234, 8, 58, 36)
            NativeBridge.layoutSetClickable(postbox)
            NativeBridge.layoutSetPageNav(postbox, "page_category_postbox_0")
            hintedIconWidgetLabel(postbox, "ico_postbox", "\uF0E0", PAPER, 18, profile, visualSpec.widget("home_postbox_icon"), 7, 7, 0)
            val id = "home_postbox_age"
            hintedWidgetLabel(postbox, id, "-", MUTED, 10, profile, visualSpec.widget(id), 8, -6, 0)
            NativeBridge.layoutSetWidgetFormat(id, "timestamp_compact")
            schema.overview.postboxEntities.forEach { entity ->
                NativeBridge.layoutBindEntityLabel(entity, id)
                NativeBridge.layoutSetEntityTypeHint(entity, "timestamp")
                entities += entity
            }
        }

        val menu = hintedPageCard(page, visualSpec.widget("home_menu_badge"), profile, 298, 8, 82, 36)
        hintedLabel(menu, schema.menuLabel, WHITE, 14, profile, visualSpec.widget("home_menu_label"), 9, 0, 0)
        NativeBridge.layoutSetClickable(menu)
        NativeBridge.layoutSetPageNav(menu, "page_menu")
        val clock = hintedPageCard(page, visualSpec.widget("home_clock_badge"), profile, 388, 8, 82, 36)
        hintedWidgetLabel(clock, "lbl_time", "--:--", MUTED, 18, profile, visualSpec.widget("home_sleep_time"), 9, 0, 0)
    }

    private fun createMenu(
        schema: HasperSchemaV2,
        categories: List<CategoryDefinition>,
        entities: MutableSet<String>,
    ) {
        val profile = schema.profile
        val page = NativeBridge.layoutGetPageHandle("page_menu")
        NativeBridge.layoutSetPageParent(page, "page_home")
        val back = hintedPageCard(page, visualSpec.widget("menu_back"), profile, profile.margin, 8, 40, 40)
        hintedLabel(back, "<", ACCENT, 20, profile, visualSpec.widget("menu_back_label"), 9, 0, 0)
        NativeBridge.layoutSetClickable(back)
        NativeBridge.layoutSetPageNav(back, "page_home")
        hintedLabel(page, schema.menuLabel, WHITE, 28, profile, visualSpec.widget("menu_title"), 2, 0, 14)
        categories.forEachIndexed { index, category ->
            val summaryHint = visualSpec.widget("menu_${category.key}_summary")
            val tileHint = summaryHint?.parent
            val tile = hintedCard(page, tileHint?.asWidgetSpec(), 16, 60 + index * 66, 448, 60)
            if (category.key == "postbox") {
                hintedIconWidgetLabel(tile, "ico_postbox_menu", category.icon, menuIconColor(category.key), 24, profile, null, 7, 18, 0)
            } else {
                hintedIconLabel(tile, category.icon, menuIconColor(category.key), 24, profile, null, 7, 18, 0)
            }
            hintedLabel(tile, category.title, WHITE, 18, profile, null, 7, 60, 0)
            if (category.items.isNotEmpty()) {
                NativeBridge.layoutSetClickable(tile)
                NativeBridge.layoutSetPageNav(tile, category.pageId(0))
            }
            createMenuSummary(tile, category, schema, profile, summaryHint, entities)
        }
    }

    private fun createMenuSummary(
        tile: Long,
        category: CategoryDefinition,
        schema: HasperSchemaV2,
        profile: HasperSchemaV2.DisplayProfile,
        hint: YamlWidgetSpec?,
        entities: MutableSet<String>,
    ) {
        fun summaryLabel(id: String, y: Int = 0): Long =
            hintedWidgetLabel(tile, id, "-", MUTED, 13, profile, hint, 8, -18, y).also { label ->
                hint?.width?.let { NativeBridge.layoutSetWidth(label, it) }
                hint?.textAlign?.let { NativeBridge.layoutSetTextAlign(label, it) }
            }

        when (category.key) {
            "lights" -> {
                val id = "menu_lights_summary"
                summaryLabel(id)
                schema.rooms.flatMap { it.controls }.filter { it.type == HasperSchemaV2.ControlType.LIGHT }.forEach {
                    NativeBridge.layoutBindEntityLabel(it.entity, id)
                    NativeBridge.layoutSetEntityTypeHint(it.entity, "light")
                    entities += it.entity
                }
            }
            "climate" -> {
                val id = "menu_climate_summary"
                summaryLabel(id)
                schema.rooms.forEach { room ->
                    room.temperatureEntity?.let {
                        NativeBridge.layoutBindEntityLabel(it, id)
                        NativeBridge.layoutSetEntityTypeHint(it, "temperature")
                        entities += it
                    }
                    room.humidityEntity?.let {
                        NativeBridge.layoutBindEntityLabel(it, id)
                        NativeBridge.layoutSetEntityTypeHint(it, "humidity")
                        entities += it
                    }
                }
            }
            "media" -> {
                val id = "menu_media_summary"
                summaryLabel(id)
                schema.rooms.flatMap { it.media }.forEach {
                    NativeBridge.layoutBindEntityLabel(it.entity, id)
                    NativeBridge.layoutSetEntityTypeHint(it.entity, "media_player")
                    NativeBridge.layoutSetMediaDisplayName(it.entity, it.name)
                    entities += it.entity
                }
            }
            "security" -> schema.overview.alarmEntity?.let {
                val id = "menu_security_summary"
                summaryLabel(id)
                NativeBridge.layoutBindEntityLabel(it, id)
                NativeBridge.layoutSetEntityTypeHint(it, "alarm")
                entities += it
                schema.rooms.flatMap { room -> room.doorEntities }.forEach { door ->
                    NativeBridge.layoutBindEntityLabel(door, id)
                    NativeBridge.layoutSetEntityTypeHint(door, "door")
                    entities += door
                }
            }
            "energy" -> {
                val id = "menu_energy_summary"
                summaryLabel(id)
                schema.overview.energyPowerEntity?.let {
                    NativeBridge.layoutBindEntityLabel(it, id)
                    NativeBridge.layoutSetEntityTypeHint(it, "power")
                    entities += it
                }
                schema.overview.energyConsumptionEntity?.let {
                    NativeBridge.layoutBindEntityLabel(it, id)
                    NativeBridge.layoutSetEntityTypeHint(it, "energy")
                    entities += it
                }
                schema.overview.energyCostEntity?.let {
                    NativeBridge.layoutBindEntityLabel(it, id)
                    NativeBridge.layoutSetEntityTypeHint(it, "cost")
                    entities += it
                }
            }
            "postbox" -> {
                val id = "menu_postbox_summary"
                summaryLabel(id)
                schema.overview.postboxEntities.forEach {
                    NativeBridge.layoutBindEntityLabel(it, id)
                    NativeBridge.layoutSetEntityTypeHint(it, "timestamp")
                    entities += it
                }
                NativeBridge.layoutSetWidgetFormat(id, "timestamp_menu")
            }
        }
    }

    private fun createCategoryPages(
        schema: HasperSchemaV2,
        category: CategoryDefinition,
        entities: MutableSet<String>,
    ) {
        val pages = categoryPages(schema, category)
        pages.forEachIndexed { pageIndex, items ->
            val page = NativeBridge.layoutGetPageHandle(category.pageId(pageIndex))
            NativeBridge.layoutSetPageParent(page, "page_menu")
            val back = hintedPageCard(page, visualSpec.widget("category_back"), schema.profile, 12, 10, 40, 40)
            hintedLabel(back, "<", ACCENT, 24, schema.profile, visualSpec.widget("category_back_label"), 9, 0, 0)
            NativeBridge.layoutSetClickable(back)
            NativeBridge.layoutSetPageNav(back, "page_menu")
            val headerIcon = visualSpec.widget("category_header_icon")
            hintedIconLabel(page, category.icon, menuIconColor(category.key), 24, schema.profile, headerIcon?.withoutContentStyle(), 1, 64, 18)
            val titleHint = visualSpec.widget("category_title")
            val title = hintedLabel(page, category.title, WHITE, 28, schema.profile, titleHint, 1, 96, 14)
            titleHint?.width?.let { NativeBridge.layoutSetWidth(title, it) }

            items.forEachIndexed { index, item ->
                val mediaLayout = category.key == "media"
                val lightsLayout = category.key == "lights"
                val categoryLayout = schema.categoryLayouts[category.key]
                val slot = index + 1
                val tileHint = visualSpec.widget("category_item_$slot")
                val geometry = categoryTileGeometry(schema, category.key, index, tileHint)
                val tile = card(
                    page,
                    geometry.x,
                    geometry.y,
                    geometry.width,
                    geometry.height,
                    radius = geometry.radius,
                    background = if (item.outside) OUTSIDE_CARD else geometry.background,
                )
                val iconId = "category_icon_${category.key}_${pageIndex}_$index"
                hintedIconWidgetLabel(
                    tile,
                    iconId,
                    item.icon,
                    item.color,
                    24,
                    schema.profile,
                    visualSpec.widget("category_icon_$slot")
                        ?.withoutContentStyle()
                        ?.copy(x = categoryLayout?.iconX ?: visualSpec.widget("category_icon_$slot")?.x),
                    7,
                    14,
                    0,
                )
                val id = "category_${category.key}_${pageIndex}_$index"
                if (mediaLayout) {
                    val value = hintedWidgetLabel(
                        tile,
                        id,
                        "-",
                        BLUE,
                        14,
                        schema.profile,
                        null,
                        1,
                        categoryLayout?.valueX ?: 52,
                        categoryLayout?.valueY ?: 9,
                    )
                    NativeBridge.layoutSetWidth(value, categoryLayout?.valueWidth ?: 378)
                    NativeBridge.layoutSetWidgetFormat(id, "media_named_room|${item.name.substringBefore(" · ")}")
                } else if (lightsLayout) {
                    val roomName = item.name.substringBefore(" · ")
                    val lightName = item.name.substringAfter(" · ")
                    val roomLine = if (item.group) "$roomName · ${schema.deviceLabels.group}" else roomName
                    hintedLabel(tile, roomLine, MUTED, 12, schema.profile, visualSpec.widget("category_room_$slot"), 1, 52, 13)
                    hintedLabel(tile, lightName, WHITE, 14, schema.profile, visualSpec.widget("category_label_$slot"), 1, 52, 36)
                } else {
                    hintedLabel(
                        tile,
                        item.heading ?: item.name,
                        MUTED,
                        12,
                        schema.profile,
                        visualSpec.widget("category_room_$slot"),
                        1,
                        52,
                        13,
                    )
                    val valueHint = visualSpec.widget("category_label_$slot")
                    val value = hintedWidgetLabel(tile, id, "-", WHITE, 14, schema.profile, valueHint, 1, 52, 36)
                    valueHint?.width?.let { NativeBridge.layoutSetWidth(value, it) }
                }
                item.entities.forEachIndexed { entityIndex, entity ->
                    if (!lightsLayout) NativeBridge.layoutBindEntityLabel(entity, id)
                    (item.typeHints.getOrNull(entityIndex) ?: item.typeHint)?.let {
                        NativeBridge.layoutSetEntityTypeHint(entity, it)
                    }
                    if (mediaLayout) NativeBridge.layoutSetMediaDisplayName(entity, item.name.substringAfter(" · "))
                    entities += entity
                }
                if (category.key in setOf("lights", "media", "security") || (category.key == "climate" && item.control != null)) {
                    item.entities.forEach { entity -> NativeBridge.layoutBindEntityIcon(entity, iconId) }
                }
                item.format?.let { NativeBridge.layoutSetWidgetFormat(id, it) }
                item.control?.let { control ->
                    bindAction(tile, control)
                    NativeBridge.layoutSetWidgetId(tile, "category_button_${category.key}_${pageIndex}_$index")
                    NativeBridge.layoutBindEntityButton(control.entity, "category_button_${category.key}_${pageIndex}_$index")
                    if (control.type == HasperSchemaV2.ControlType.LIGHT) {
                        NativeBridge.layoutSetLightPopupAction(tile, control.entity)
                    }
                }
            }

            if (pages.size > 1) {
                if (pageIndex > 0) {
                    val hint = visualSpec.widget("category_previous")
                    val previous = hintedCard(page, hint, 16, 398, 142, 54)
                    hintedLabel(previous, hint?.childLabels?.firstOrNull()?.text ?: "<", WHITE, 18, schema.profile, hint?.childLabels?.firstOrNull(), 9, 0, 0)
                    NativeBridge.layoutSetClickable(previous)
                    NativeBridge.layoutSetPageNav(previous, category.pageId(pageIndex - 1))
                }
                val pageHint = visualSpec.widget("category_page_number")
                val pageNumber = hintedLabel(page, "${pageIndex + 1} / ${pages.size}", MUTED, 14, schema.profile, pageHint, 5, 0, -44)
                pageHint?.width?.let { NativeBridge.layoutSetWidth(pageNumber, it) }
                pageHint?.textAlign?.let { NativeBridge.layoutSetTextAlign(pageNumber, it) }
                if (pageIndex < pages.lastIndex) {
                    val hint = visualSpec.widget("category_next")
                    val next = hintedCard(page, hint, 322, 398, 142, 54)
                    hintedLabel(next, hint?.childLabels?.firstOrNull()?.text ?: ">", WHITE, 18, schema.profile, hint?.childLabels?.firstOrNull(), 9, 0, 0)
                    NativeBridge.layoutSetClickable(next)
                    NativeBridge.layoutSetPageNav(next, category.pageId(pageIndex + 1))
                }
            }
        }
    }

    private fun categoryDefinitions(schema: HasperSchemaV2): List<CategoryDefinition> {
        fun controls(
            type: HasperSchemaV2.ControlType,
            rooms: List<HasperSchemaV2.Room> = schema.rooms,
        ): List<CategoryItem> = rooms.flatMap { room ->
            (room.controls + room.media).filter { it.type == type }.map { control ->
                CategoryItem(
                    name = "${room.name} · ${control.name}",
                    icon = control.icon,
                    color = iconColor(control.type),
                    entities = listOf(control.entity),
                    typeHint = when (control.type) {
                        HasperSchemaV2.ControlType.LIGHT -> "light"
                        HasperSchemaV2.ControlType.MEDIA -> "media_player"
                        HasperSchemaV2.ControlType.CLIMATE -> "climate"
                        else -> null
                    },
                    control = control,
                    group = control.group,
                    outside = room.section == "outside",
                )
            }
        }

        val roomsByKey = schema.rooms.associateBy { it.key }
        fun environment(key: String): CategoryItem? = roomsByKey[key]?.let { room ->
            val pressure = room.specials.firstOrNull { it.key == "pressure" }
            val entities = listOfNotNull(room.temperatureEntity, room.humidityEntity) + pressure?.entities.orEmpty().take(1)
            if (entities.isEmpty()) return@let null
            CategoryItem(
                name = room.name,
                icon = "󱪀",
                color = BLUE,
                entities = entities,
                typeHints = listOfNotNull(
                    room.temperatureEntity?.let { "temperature" },
                    room.humidityEntity?.let { "humidity" },
                ) + pressure?.typeHints.orEmpty().take(1),
                outside = room.section == "outside",
            )
        }
        fun roomControl(roomKey: String, controlKey: String): CategoryItem? = roomsByKey[roomKey]?.let { room ->
            room.controls.firstOrNull { it.key == controlKey }?.let { control ->
                CategoryItem(
                    name = "${room.name} · ${control.name}",
                    heading = room.name,
                    icon = control.icon,
                    color = iconColor(control.type),
                    entities = listOf(control.entity),
                    typeHint = when (control.type) {
                        HasperSchemaV2.ControlType.CLIMATE -> "climate"
                        HasperSchemaV2.ControlType.FAN -> "fan"
                        HasperSchemaV2.ControlType.COVER -> "cover"
                        else -> control.type.name.lowercase()
                    },
                    control = control,
                    outside = room.section == "outside",
                    format = "state_named|${control.name}",
                )
            }
        }
        fun roomSpecial(roomKey: String, specialKey: String): CategoryItem? = roomsByKey[roomKey]?.let { room ->
            room.specials.firstOrNull { it.key == specialKey }?.let { special ->
                CategoryItem(
                    name = "${room.name} · ${special.name}",
                    heading = room.name,
                    icon = special.icon,
                    color = BLUE,
                    entities = special.entities,
                    typeHints = special.typeHints,
                    outside = room.section == "outside",
                )
            }
        }
        val climate = buildList {
            environment("bedroom")?.let(::add)
            roomControl("bedroom", "cortina")?.let(::add)
            environment("bathroom")?.let(::add)
            roomSpecial("bathroom", "fan")?.let(::add)
            listOf("guestroom", "office", "kitchen").forEach { environment(it)?.let(::add) }
            environment("guest_wc")?.let(::add)
            roomSpecial("guest_wc", "fan")?.let(::add)
            listOf("entrance", "living", "cinema", "laundry").forEach { environment(it)?.let(::add) }
            environment("altan")?.let(::add)
            roomControl("altan", "awning")?.let(::add)
            environment("garage")?.let(::add)
            schema.overview.heatingEntity?.let {
                add(
                    CategoryItem(
                        schema.deviceLabels.heating,
                        "\uF06D",
                        ORANGE,
                        listOf(it),
                        "climate",
                        heading = schema.homeLabel,
                        format = "state_named|${schema.deviceLabels.heating}",
                    ),
                )
            }
        }
        val security = buildList {
            schema.overview.alarmEntity?.let {
                add(CategoryItem(schema.deviceLabels.alarm, "\uF3ED", ACCENT, listOf(it), "alarm"))
            }
            schema.rooms.forEach { room ->
                room.doorEntities.forEach {
                    add(CategoryItem("${room.name} · ${schema.deviceLabels.door}", "\uF52A", MUTED, listOf(it), "door", outside = room.section == "outside"))
                }
                room.specials.firstOrNull { it.key == "garage_contact" }?.let { special ->
                    add(CategoryItem("${room.name} · ${special.name}", "󱋓", MUTED, special.entities, "garage_door", outside = room.section == "outside"))
                }
                room.smokeEntities.forEach {
                    add(CategoryItem("${room.name} · Rök", "\uF06D", ACCENT, listOf(it), "smoke", outside = room.section == "outside"))
                }
            }
        }
        val energy = listOfNotNull(
            schema.overview.energyPowerEntity?.let { CategoryItem(schema.deviceLabels.power, "\uF0E7", YELLOW, listOf(it), "power", format = "%.0f W") },
            schema.overview.energyAverageEntity?.let { CategoryItem(schema.deviceLabels.average, "\uF0E7", YELLOW, listOf(it), "power", format = "%.0f W") },
            schema.overview.energyMaximumEntity?.let { CategoryItem(schema.deviceLabels.maximum, "\uF0E7", YELLOW, listOf(it), "power", format = "%.0f W") },
            schema.overview.energyPriceEntity?.let { CategoryItem(schema.deviceLabels.price, "\uF0E7", YELLOW, listOf(it), format = "%.2f kr/kWh") },
            schema.overview.energyMonthEntity?.let { CategoryItem(schema.deviceLabels.month, "\uF0E7", YELLOW, listOf(it), "cost", format = "%.0f kr") },
            schema.overview.energyHourEntity?.let { CategoryItem(schema.deviceLabels.hour, "\uF0E7", YELLOW, listOf(it), "energy", format = "%.2f kWh") },
            schema.overview.energyConsumptionEntity?.let { CategoryItem(schema.deviceLabels.consumption, "\uF0E7", YELLOW, listOf(it), "energy", format = "%.2f kWh") },
            schema.overview.energyPhaseEntities.takeIf { it.isNotEmpty() }?.let {
                CategoryItem(schema.deviceLabels.phases, "\uF1E6", YELLOW, it, typeHints = List(it.size) { "phase_current" })
            },
        )
        val postbox = schema.overview.postboxEntities.mapIndexed { index, entity ->
            val sensorName = if (index == 0) schema.deviceLabels.flap else schema.deviceLabels.door
            CategoryItem(
                schema.deviceLabels.postbox,
                if (index == 0) "\uF0E0" else "\uF466",
                PAPER,
                listOf(entity),
                "timestamp",
                format = "timestamp_named|$sensorName",
            )
        }
        return listOf(
            CategoryDefinition(
                "lights",
                schema.deviceLabels.lights,
                "\uF0EB",
                controls(
                    HasperSchemaV2.ControlType.LIGHT,
                    LIGHT_ROOM_ORDER.mapNotNull { key -> schema.rooms.firstOrNull { it.key == key } },
                ),
            ),
            CategoryDefinition("climate", schema.deviceLabels.climate, "\uF2C9", climate),
            CategoryDefinition(
                "media",
                schema.deviceLabels.media,
                "\uF028",
                controls(HasperSchemaV2.ControlType.MEDIA)
                    .let { items ->
                        val lastIndexByEntity = items.withIndex().associate { (index, item) -> item.entities.single() to index }
                        items.filterIndexed { index, item -> lastIndexByEntity[item.entities.single()] == index }
                    },
            ),
            CategoryDefinition("security", schema.deviceLabels.security, "\uF3ED", security),
            CategoryDefinition("energy", schema.deviceLabels.energy, "\uF0E7", energy),
            CategoryDefinition("postbox", schema.deviceLabels.postbox, "\uF0E0", postbox),
        )
    }

    private fun <T> paginate(items: List<T>, requestedSizes: List<Int>): List<List<T>> {
        val sizes = requestedSizes.filter { it > 0 }.ifEmpty { listOf(CATEGORY_PAGE_SIZE) }
        val pages = mutableListOf<List<T>>()
        var offset = 0
        var page = 0
        while (offset < items.size) {
            val size = sizes.getOrElse(page) { sizes.last() }
            pages += items.drop(offset).take(size)
            offset += size
            page++
        }
        return pages
    }

    private fun categoryPages(schema: HasperSchemaV2, category: CategoryDefinition): List<List<CategoryItem>> {
        val defaultSizes = if (category.key == "climate") listOf(7, 8) else listOf(CATEGORY_PAGE_SIZE)
        return paginate(category.items, schema.categoryPageSizes[category.key] ?: defaultSizes)
    }

    internal data class CategoryTileGeometry(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val radius: Int,
        val background: Int,
    )

    internal fun categoryTileGeometry(
        schema: HasperSchemaV2,
        categoryKey: String,
        index: Int,
        hint: YamlWidgetSpec?,
    ): CategoryTileGeometry {
        schema.categoryLayouts[categoryKey]?.let { layout ->
            val column = index % layout.columns
            val row = index / layout.columns
            return CategoryTileGeometry(
                x = layout.x + column * (layout.width + layout.rowGap),
                y = layout.y + row * (layout.height + layout.rowGap),
                width = layout.width,
                height = layout.height,
                radius = hint?.radius ?: 12,
                background = hint?.backgroundColor ?: CARD,
            )
        }
        if (categoryKey == "media") {
            val firstRowY = if (schema.profile.name == "compact") 52 else 62
            return CategoryTileGeometry(16, firstRowY + index * 41, 448, 36, 12, CARD)
        }
        return CategoryTileGeometry(
            x = hint?.x ?: if (index % 2 == 0) 16 else 247,
            y = hint?.y ?: 66 + (index / 2) * 80,
            width = hint?.width ?: 217,
            height = hint?.height ?: 70,
            radius = hint?.radius ?: 12,
            background = hint?.backgroundColor ?: CARD,
        )
    }

    private fun createHomeRoomCard(
        page: Long,
        room: HasperSchemaV2.Room,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        profile: HasperSchemaV2.DisplayProfile,
        entities: MutableSet<String>,
    ) {
        val background = if (room.section == "outside") OUTSIDE_CARD else CARD
        val roomCard = card(page, x, y, width, height, background = background)
        NativeBridge.layoutSetClickable(roomCard)
        NativeBridge.layoutSetPageNav(roomCard, "page_room_${room.key}")
        val iconId = "home_icon_${room.key}"
        val iconHint = visualSpec.widget(iconId)
        hintedIconWidgetLabel(roomCard, iconId, iconHint?.text ?: room.icon, ICON_IDLE, 18, profile, iconHint, 2, 0, 5)
        room.controls.filter { it.type == HasperSchemaV2.ControlType.LIGHT }.forEach { control ->
            NativeBridge.layoutBindEntityIcon(control.entity, iconId)
            NativeBridge.layoutSetEntityTypeHint(control.entity, "light")
            entities += control.entity
        }
        label(roomCard, room.name, WHITE, scaled(12, profile), 5, 0, -5)
        room.temperatureEntity?.let { entity ->
            val id = "home_temp_${room.key}"
            val hint = visualSpec.widget(id)
            hintedWidgetLabel(roomCard, id, "-", YELLOW, 10, profile, hint, 7, 8, 4)
            NativeBridge.layoutBindEntityLabel(entity, id)
            NativeBridge.layoutSetWidgetFormat(id, "%.0f°")
            entities += entity
        }
        room.humidityEntity?.let { entity ->
            val id = "home_humidity_${room.key}"
            val hint = visualSpec.widget("home_hum_${room.key}")
            hintedWidgetLabel(roomCard, id, "-", BLUE, 10, profile, hint, 8, -8, 4)
            NativeBridge.layoutBindEntityLabel(entity, id)
            NativeBridge.layoutSetWidgetFormat(id, "%.0f%%")
            entities += entity
        }
        room.presenceEntity?.let { entity ->
            val dot = card(roomCard, 6, 7, 6, 6, 3, ICON_IDLE)
            val id = "home_presence_${room.key}"
            NativeBridge.layoutSetWidgetId(dot, id)
            NativeBridge.layoutBindEntityDot(entity, id)
            entities += entity
        }
        if (room.media.isNotEmpty()) {
            val dot = card(roomCard, width - 12, 7, 6, 6, 3, ICON_IDLE)
            val id = "home_media_${room.key}"
            NativeBridge.layoutSetWidgetId(dot, id)
            room.media.forEach { media ->
                NativeBridge.layoutBindEntityDot(media.entity, id)
                NativeBridge.layoutSetEntityTypeHint(media.entity, "media_player")
                NativeBridge.layoutSetMediaDisplayName(media.entity, room.name)
                entities += media.entity
            }
        }
        room.doorEntities.forEach { entities += it }
    }

    private fun createRoomPage(
        schema: HasperSchemaV2,
        room: HasperSchemaV2.Room,
        entities: MutableSet<String>,
    ) {
        val profile = schema.profile
        val pageId = "page_room_${room.key}"
        val page = NativeBridge.layoutGetPageHandle(pageId)
        NativeBridge.layoutSetPageParent(page, "page_home")
        val back = hintedPageCard(page, visualSpec.widget("room_back"), profile, profile.margin, 8, 40, 40)
        hintedLabel(back, "<", ACCENT, 20, profile, visualSpec.widget("room_back_label"), 9, 0, 0)
        NativeBridge.layoutSetClickable(back)
        NativeBridge.layoutSetPageNav(back, "page_home")
        val roomIcon = visualSpec.widget("home_icon_${room.key}")?.text ?: room.icon
        hintedIconLabel(page, roomIcon, MUTED, 24, profile, visualSpec.widget("room_header_icon"), 1, 64, 18)
        val titleHint = visualSpec.widget("room_title")
        val title = hintedLabel(page, room.name, WHITE, 28, profile, titleHint, 1, 96, 14)
        titleHint?.width?.let { NativeBridge.layoutSetWidth(title, it) }

        room.temperatureEntity?.let { entity ->
            val id = "room_temp_${room.key}"
            hintedWidgetLabel(page, id, "-", YELLOW, 24, profile, visualSpec.widget("room_temperature"), 1, 16, 58)
            NativeBridge.layoutBindEntityLabel(entity, id)
            NativeBridge.layoutSetWidgetFormat(id, "%.1f °C")
            entities += entity
        }
        room.humidityEntity?.let { entity ->
            val id = "room_humidity_${room.key}"
            hintedWidgetLabel(page, id, "-", BLUE, 24, profile, visualSpec.widget("room_humidity"), 1, 100, 58)
            NativeBridge.layoutBindEntityLabel(entity, id)
            NativeBridge.layoutSetWidgetFormat(id, "%.0f%%")
            entities += entity
        }
        createRoomSceneButtons(page, room, profile, entities)

        var indicatorX = -18
        if (room.doorEntities.isNotEmpty()) {
            val id = "room_door_${room.key}"
            hintedIconWidgetLabel(page, id, "\uF52B", ICON_IDLE, 18, profile, visualSpec.widget("room_door"), 3, indicatorX, 18)
            room.doorEntities.forEach {
                NativeBridge.layoutBindEntityIcon(it, id)
                NativeBridge.layoutSetEntityTypeHint(it, "door")
                entities += it
            }
            indicatorX -= 34
        }
        room.specials.firstOrNull { it.key == "garage_contact" }?.entities?.firstOrNull()?.let { entity ->
            val id = "room_garage_door_${room.key}"
            hintedIconWidgetLabel(page, id, "󱋓", ICON_IDLE, 18, profile, visualSpec.widget("room_garage_contact"), 3, indicatorX, 18)
            NativeBridge.layoutBindEntityIcon(entity, id)
            NativeBridge.layoutSetEntityTypeHint(entity, "garage_door")
            entities += entity
            indicatorX -= 34
        }
        room.presenceEntity?.let {
            val id = "room_presence_${room.key}"
            hintedIconWidgetLabel(page, id, "\uF554", ICON_IDLE, 18, profile, visualSpec.widget("room_presence"), 3, indicatorX, 18)
            NativeBridge.layoutBindEntityIcon(it, id)
            entities += it
            indicatorX -= 34
        }
        if (room.smokeEntities.isNotEmpty()) {
            val id = "room_smoke_${room.key}"
            hintedIconWidgetLabel(page, id, "\uF06D", ACCENT, 18, profile, visualSpec.widget("room_smoke"), 3, indicatorX, 18)
            room.smokeEntities.forEach {
                NativeBridge.layoutBindEntityIcon(it, id)
                NativeBridge.layoutSetEntityTypeHint(it, "smoke")
                entities += it
            }
        }

        val allControls = room.controls.filter { it.type != HasperSchemaV2.ControlType.COVER }
        val tiledSpecials = room.specials.filter {
            it.key == "fridge" || it.key == "cube" || it.key == "neighbourhood_tire"
        }
        val tileCount = (allControls.size + tiledSpecials.size).coerceAtMost(6)
        val columns = 3
        val gap = 10
        val margin = profile.margin
        val width = (profile.width - margin * 2 - gap * (columns - 1)) / columns
        val height = if (tileCount <= 3) 122 else 116
        val startY = if (tileCount <= 3) 122 else 104
        fun tileX(index: Int): Int {
            val column = when (tileCount) {
                1 -> 1
                2 -> if (index == 0) 0 else 2
                else -> index % columns
            }
            return margin + column * (width + gap)
        }
        allControls.take(6).forEachIndexed { index, control ->
            val x = tileX(index)
            val y = startY + (index / columns) * (height + gap)
            val controlCard = card(page, x, y, width, height)
            iconLabel(controlCard, control.icon, iconColor(control.type), 24, profile, 2, 0, 14)
            label(controlCard, control.name, WHITE, scaled(14, profile), 5, 0, -12)
            bindAction(controlCard, control)
            val id = "control_${room.key}_${control.key}"
            NativeBridge.layoutSetWidgetId(controlCard, id)
            NativeBridge.layoutBindEntityButton(control.entity, id)
            if (control.type == HasperSchemaV2.ControlType.LIGHT) {
                NativeBridge.layoutSetLightPopupAction(controlCard, control.entity)
            }
            entities += control.entity
        }
        tiledSpecials.take(6 - allControls.size).forEachIndexed { specialIndex, special ->
            val index = allControls.size + specialIndex
            val x = tileX(index)
            val y = startY + (index / columns) * (height + gap)
            createRoomSpecialTile(page, room, special, x, y, width, height, profile, entities)
        }
        createRoomMediaLine(page, room, profile, entities)
        createRoomSecondaryMediaLine(page, room, profile, entities)
        createRoomSpecials(page, room, profile, entities)
        room.controls.firstOrNull { it.type == HasperSchemaV2.ControlType.COVER }?.let { control ->
            createCoverControls(page, control, margin, 380, profile.width - margin * 2, 64, profile, schema.coverActions, entities)
        }
    }

    private fun createRoomMediaLine(
        page: Long,
        room: HasperSchemaV2.Room,
        profile: HasperSchemaV2.DisplayProfile,
        entities: MutableSet<String>,
    ) {
        if (room.media.isEmpty()) return
        val panel = card(page, 16, 366, 448, 44)
        val television = room.media.first().key.contains("tv") || room.media.first().entity.contains("tv")
        val iconId = "room_media_icon_${room.key}"
        iconWidgetLabel(panel, iconId, if (television) "\uF26C" else "\uF028", BLUE, 18, profile, 7, 12, 0)
        val id = "room_media_${room.key}"
        widgetLabel(panel, id, room.media.first().name, BLUE, scaled(12, profile), 7, 44, 0)
        NativeBridge.layoutSetWidgetFormat(id, "media_named")
        room.media.take(1).forEach {
            NativeBridge.layoutBindEntityLabel(it.entity, id)
            NativeBridge.layoutBindEntityIcon(it.entity, iconId)
            NativeBridge.layoutSetEntityTypeHint(it.entity, "media_player")
            NativeBridge.layoutSetMediaDisplayName(it.entity, it.name)
            entities += it.entity
        }
        bindAction(panel, room.media.first())
        NativeBridge.layoutSetLongPressAction(
            panel,
            room.media.first().entity.substringBefore('.'),
            "turn_off",
            room.media.first().entity,
        )
    }

    private fun createRoomSecondaryMediaLine(
        page: Long,
        room: HasperSchemaV2.Room,
        profile: HasperSchemaV2.DisplayProfile,
        entities: MutableSet<String>,
    ) {
        val secondary = room.media.drop(1)
        if (secondary.isEmpty()) return
        val panel = card(page, 16, 416, 448, 44)
        val iconId = "room_secondary_media_icon_${room.key}"
        iconWidgetLabel(panel, iconId, "\uF028", BLUE, 18, profile, 7, 12, 0)
        val id = "room_secondary_media_${room.key}"
        widgetLabel(panel, id, secondary.first().name, BLUE, scaled(12, profile), 7, 44, 0)
        NativeBridge.layoutSetWidgetFormat(id, "media_named")
        secondary.forEach {
            NativeBridge.layoutBindEntityLabel(it.entity, id)
            NativeBridge.layoutBindEntityIcon(it.entity, iconId)
            NativeBridge.layoutSetEntityTypeHint(it.entity, "media_player")
            NativeBridge.layoutSetMediaDisplayName(it.entity, it.name)
            entities += it.entity
        }
        bindAction(panel, secondary.first())
        NativeBridge.layoutSetLongPressAction(
            panel,
            secondary.first().entity.substringBefore('.'),
            "turn_off",
            secondary.first().entity,
        )
    }

    private fun createRoomSceneButtons(
        page: Long,
        room: HasperSchemaV2.Room,
        profile: HasperSchemaV2.DisplayProfile,
        entities: MutableSet<String>,
    ) {
        room.scenes.take(2).forEach { scene ->
            val isOn = scene.role.equals("on", ignoreCase = true)
            val hint = visualSpec.widget(if (isOn) "room_scene_on_button" else "room_scene_off_button")
            val button = hintedCard(page, hint, if (isOn) 16 else 336, 54, 128, 38)
            val iconHint = hint?.childLabels?.firstOrNull()
            val labelHint = hint?.childLabels?.getOrNull(1)
            hintedIconLabel(button, iconHint?.text ?: "󰏘", if (isOn) PURPLE else MUTED, 18, profile, iconHint, 7, 8, 0)
            hintedLabel(button, scene.name, WHITE, 11, profile, labelHint, 7, 36, 0)
            NativeBridge.layoutSetServiceAction(button, "scene", "turn_on", scene.entity)
            NativeBridge.layoutSetLongPressPageNav(button, scenePageId(room, 0))
            entities += scene.entity
        }
    }

    private fun createRoomScenePages(
        schema: HasperSchemaV2,
        room: HasperSchemaV2.Room,
        entities: MutableSet<String>,
    ) {
        val pages = room.scenes.chunked(SCENE_PAGE_SIZE)
        pages.forEachIndexed { pageIndex, scenes ->
            val page = NativeBridge.layoutGetPageHandle(scenePageId(room, pageIndex))
            NativeBridge.layoutSetPageParent(page, "page_room_${room.key}")
            val back = card(page, schema.profile.margin, 8, 40, 40, 20)
            label(back, "<", ACCENT, scaled(20, schema.profile), 9, 0, 0)
            NativeBridge.layoutSetClickable(back)
            NativeBridge.layoutSetPageNav(back, "page_room_${room.key}")
            label(page, "${room.name} · ${schema.deviceLabels.scenes}", WHITE, scaled(26, schema.profile), 2, 0, 14)

            scenes.forEachIndexed { index, scene ->
                val button = card(page, 32, 76 + index * 68, 416, 56)
                iconLabel(button, "󰏘", PURPLE, 20, schema.profile, 7, 18, 0)
                label(button, scene.name, WHITE, scaled(16, schema.profile), 7, 58, 0)
                NativeBridge.layoutSetServiceAction(button, "scene", "turn_on", scene.entity)
                NativeBridge.layoutSetPageNav(button, "page_room_${room.key}")
                entities += scene.entity
            }

            if (pages.size > 1) {
                if (pageIndex > 0) {
                    val previous = card(page, 32, 424, 120, 40)
                    label(previous, "<", ACCENT, scaled(16, schema.profile), 9, 0, 0)
                    NativeBridge.layoutSetClickable(previous)
                    NativeBridge.layoutSetPageNav(previous, scenePageId(room, pageIndex - 1))
                }
                label(page, "${pageIndex + 1}/${pages.size}", MUTED, scaled(12, schema.profile), 2, 0, 438)
                if (pageIndex < pages.lastIndex) {
                    val next = card(page, 328, 424, 120, 40)
                    label(next, ">", ACCENT, scaled(16, schema.profile), 9, 0, 0)
                    NativeBridge.layoutSetClickable(next)
                    NativeBridge.layoutSetPageNav(next, scenePageId(room, pageIndex + 1))
                }
            }
        }
    }

    private fun scenePageId(room: HasperSchemaV2.Room, index: Int) = "page_room_${room.key}_scenes_$index"

    private fun createRoomSpecials(
        page: Long,
        room: HasperSchemaV2.Room,
        profile: HasperSchemaV2.DisplayProfile,
        entities: MutableSet<String>,
    ) {
        if (room.key == "office") {
            createOfficeFanControls(page, room, profile, entities)
            return
        }
        val specials = room.specials.filterNot {
            it.key == "cube" || it.key == "fridge" || it.key == "neighbourhood_tire" ||
                it.key == "neighbourhood_tire_count" || it.key == "garage_contact" ||
                (room.key == "kitchen" && it.key == "fridge_door")
        }.take(2)
        if (specials.isEmpty()) return
        val gap = if (specials.size == 1) 0 else 8
        val width = (448 - gap) / specials.size
        specials.forEachIndexed { index, special ->
            val panel = card(page, 16 + index * (width + gap), 416, width, 44)
            val id = "room_special_${room.key}_${special.key}"
            if (special.presentation == "status") {
                val value = widgetLabel(panel, id, "-", MUTED, scaled(14, profile), 9, 0, 0)
                NativeBridge.layoutSetWidth(value, width - 32)
                NativeBridge.layoutSetTextAlign(value, 2)
                special.entities.forEachIndexed { entityIndex, entity ->
                    NativeBridge.layoutBindEntityLabel(entity, id)
                    special.typeHints.getOrNull(entityIndex)?.let {
                        NativeBridge.layoutSetEntityTypeHint(entity, it)
                    }
                    entities += entity
                }
                special.format?.let { NativeBridge.layoutSetWidgetFormat(id, it) }
                return@forEachIndexed
            }
            if (special.key == "postbox_status") {
                iconWidgetLabel(panel, "ico_postbox_room", special.icon, PAPER, 18, profile, 7, 10, 0)
            } else {
                iconLabel(panel, special.icon, MUTED, 18, profile, 7, 10, 0)
            }
            label(panel, special.name, MUTED, scaled(9, profile), 7, 40, -9)
            widgetLabel(panel, id, "-", WHITE, scaled(11, profile), 7, 40, 9)
            special.entities.forEachIndexed { entityIndex, entity ->
                NativeBridge.layoutBindEntityLabel(entity, id)
                special.typeHints.getOrNull(entityIndex)?.let {
                    NativeBridge.layoutSetEntityTypeHint(entity, it)
                }
                entities += entity
            }
            special.format?.let { NativeBridge.layoutSetWidgetFormat(id, it) }
            if (special.actionEntity != null && special.actionService != null) {
                NativeBridge.layoutSetServiceAction(
                    panel,
                    special.actionEntity.substringBefore('.'),
                    special.actionService,
                    special.actionEntity,
                )
            }
        }
    }

    private fun createRoomSpecialTile(
        page: Long,
        room: HasperSchemaV2.Room,
        special: HasperSchemaV2.Special,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        profile: HasperSchemaV2.DisplayProfile,
        entities: MutableSet<String>,
    ) {
        val tile = card(page, x, y, width, height)
        val iconId = "room_special_tile_icon_${room.key}_${special.key}"
        val initialIcon = if (special.key == "cube") "\uF11B" else special.icon
        iconWidgetLabel(tile, iconId, initialIcon, MUTED, 24, profile, 2, 0, 14)
        label(tile, special.name, WHITE, scaled(14, profile), 5, 0, -12)
        val valueId = "room_special_tile_value_${room.key}_${special.key}"
        widgetLabel(tile, valueId, "-", MUTED, scaled(11, profile), 9, 0, 9)

        val folded = if (room.key == "kitchen" && special.key == "fridge") {
            special.entities + room.specials.firstOrNull { it.key == "fridge_door" }?.entities.orEmpty()
        } else {
            special.entities
        }
        folded.forEachIndexed { index, entity ->
            NativeBridge.layoutBindEntityLabel(entity, valueId)
            val typeHint = special.typeHints.getOrNull(index)
                ?: room.specials.firstOrNull { it.key == "fridge_door" }?.typeHints?.firstOrNull()
            typeHint?.let { NativeBridge.layoutSetEntityTypeHint(entity, it) }
            if (typeHint == "door") NativeBridge.layoutBindEntityIcon(entity, iconId)
            entities += entity
        }
        if (special.key == "cube") {
            special.entities.firstOrNull()?.let { entity ->
                NativeBridge.layoutBindEntityLabel(entity, iconId)
                NativeBridge.layoutSetWidgetFormat(iconId, "cube_icon")
            }
        }
        if (special.key == "neighbourhood_tire") {
            special.historyEntity?.let { historyEntity ->
                NativeBridge.layoutSetClickable(tile)
                NativeBridge.layoutSetPageNav(tile, "page_tire_history")
                entities += historyEntity
            }
            room.specials.firstOrNull { it.key == "neighbourhood_tire_count" }
                ?.entities
                ?.firstOrNull()
                ?.let { entity ->
                    val countId = "room_special_tile_count_${room.key}_${special.key}"
                    widgetLabel(tile, countId, "-", MUTED, scaled(10, profile), 3, -8, 40)
                    NativeBridge.layoutBindEntityLabel(entity, countId)
                    NativeBridge.layoutSetWidgetFormat(countId, "%s/h")
                    entities += entity
                }
        }
        special.format?.let { NativeBridge.layoutSetWidgetFormat(valueId, it) }
    }

    private fun createTireHistoryPage(
        schema: HasperSchemaV2,
        special: HasperSchemaV2.Special,
        historyEntity: String,
        entities: MutableSet<String>,
    ) {
        val page = NativeBridge.layoutGetPageHandle("page_tire_history")
        NativeBridge.layoutSetPageParent(page, "page_room_garage")
        val back = card(page, schema.profile.margin, 8, 40, 40, 20)
        label(back, "<", ACCENT, scaled(20, schema.profile), 9, 0, 0)
        NativeBridge.layoutSetClickable(back)
        NativeBridge.layoutSetPageNav(back, "page_room_garage")
        label(page, special.name, WHITE, scaled(26, schema.profile), 2, 0, 14)
        val panel = card(page, 16, 70, 448, 300)
        iconLabel(panel, "󰅐", MUTED, 20, schema.profile, 1, 18, 18)
        val history = widgetLabel(panel, "tire_history", "-", WHITE, scaled(16, schema.profile), 1, 64, 18)
        NativeBridge.layoutSetWidth(history, 360)
        NativeBridge.layoutBindEntityLabel(historyEntity, "tire_history")
        entities += historyEntity
    }

    private fun createOfficeFanControls(
        page: Long,
        room: HasperSchemaV2.Room,
        profile: HasperSchemaV2.DisplayProfile,
        entities: MutableSet<String>,
    ) {
        room.specials.firstOrNull { it.key == "oscillation" }?.let { special ->
            val panel = card(page, 16, 416, 140, 44)
            val iconId = "room_office_oscillation_icon"
            iconWidgetLabel(panel, iconId, special.icon, ICON_IDLE, 18, profile, 7, 10, 0)
            label(panel, special.name, WHITE, scaled(11, profile), 8, -10, 0)
            special.entities.firstOrNull()?.let { entity ->
                NativeBridge.layoutSetWidgetId(panel, "room_office_oscillation")
                NativeBridge.layoutBindEntityButton(entity, "room_office_oscillation")
                NativeBridge.layoutBindEntityIcon(entity, iconId)
                NativeBridge.layoutSetServiceAction(panel, entity.substringBefore('.'), "toggle", entity)
                entities += entity
            }
        }

        room.specials.firstOrNull { it.key == "speed" }?.let { special ->
            val valueId = "room_office_speed_value"
            widgetLabel(page, valueId, "${special.name}: -", MUTED, scaled(12, profile), 0, 164, 417)
            NativeBridge.layoutSetWidgetFormat(valueId, "${special.name}: %s")
            val sliderContainer = NativeBridge.layoutCreateObj(
                page, 164, 440, 132, 18, BLACK, 0, 0, 0, BLACK, 0, 0,
            )
            val slider = NativeBridge.layoutCreateSlider(sliderContainer, 3, 1, 8, 132, 7, BLUE, WHITE, 9)
            val sliderId = "room_office_speed_slider"
            NativeBridge.layoutSetWidgetId(slider, sliderId)
            special.entities.firstOrNull()?.let { entity ->
                NativeBridge.layoutBindEntityLabel(entity, valueId)
                NativeBridge.layoutBindEntityValue(entity, sliderId)
                NativeBridge.layoutSetWidgetAction(slider, "select", "select_option", entity, "option", 0)
                entities += entity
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

    private fun card(
        parent: Long,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        radius: Int = 12,
        background: Int = CARD,
    ): Long = NativeBridge.layoutCreateObj(parent, x, y, width, height, background, 255, radius, 0, BLACK, 0, 0)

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

    private fun hintedCard(
        parent: Long,
        hint: YamlWidgetSpec?,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        background: Int = CARD,
    ): Long = card(
        parent,
        hint?.x ?: x,
        hint?.y ?: y,
        hint?.width ?: width,
        hint?.height ?: height,
        radius = hint?.radius ?: 12,
        background = if (background != CARD) background else hint?.backgroundColor ?: background,
    )

    private fun hintedPageCard(
        parent: Long,
        hint: YamlWidgetSpec?,
        profile: HasperSchemaV2.DisplayProfile,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        background: Int = CARD,
    ): Long {
        val resolvedWidth = hint?.width ?: width
        val resolvedHeight = hint?.height ?: height
        val resolvedX = when (hint?.align) {
            2, 5, 9 -> (profile.width - resolvedWidth) / 2 + (hint.x ?: 0)
            3, 6, 8 -> profile.width - resolvedWidth + (hint.x ?: 0)
            else -> hint?.x ?: x
        }
        val resolvedY = when (hint?.align) {
            4, 5, 6 -> profile.contentHeight - resolvedHeight + (hint.y ?: 0)
            7, 8, 9 -> (profile.contentHeight - resolvedHeight) / 2 + (hint.y ?: 0)
            else -> hint?.y ?: y
        }
        return card(
            parent,
            resolvedX,
            resolvedY,
            resolvedWidth,
            resolvedHeight,
            radius = hint?.radius ?: 12,
            background = if (background != CARD) background else hint?.backgroundColor ?: background,
        )
    }

    private fun hintedLabel(
        parent: Long,
        text: String,
        color: Int,
        size: Int,
        profile: HasperSchemaV2.DisplayProfile,
        hint: YamlWidgetSpec?,
        align: Int,
        x: Int,
        y: Int,
    ): Long = label(
        parent,
        text,
        hint?.textColor ?: color,
        hint?.fontSize ?: scaled(size, profile),
        hintedAlign(hint, align),
        hint?.x ?: x,
        hint?.y ?: y,
    )

    private fun hintedWidgetLabel(
        parent: Long,
        id: String,
        text: String,
        color: Int,
        size: Int,
        profile: HasperSchemaV2.DisplayProfile,
        hint: YamlWidgetSpec?,
        align: Int,
        x: Int,
        y: Int,
    ): Long = hintedLabel(parent, text, color, size, profile, hint, align, x, y)
        .also { NativeBridge.layoutSetWidgetId(it, id) }

    private fun hintedPageLabel(
        parent: Long,
        text: String,
        color: Int,
        size: Int,
        profile: HasperSchemaV2.DisplayProfile,
        hint: YamlWidgetSpec?,
        align: Int,
        x: Int,
        y: Int,
    ): Long = label(
        parent,
        text,
        hint?.textColor ?: color,
        hint?.fontSize ?: scaled(size, profile),
        hintedAlign(hint, align),
        hint?.absoluteX ?: x,
        hint?.absoluteY ?: y,
    )

    private fun hintedIconLabel(
        parent: Long,
        text: String,
        color: Int,
        size: Int,
        profile: HasperSchemaV2.DisplayProfile,
        hint: YamlWidgetSpec?,
        align: Int,
        x: Int,
        y: Int,
    ): Long {
        val renderedText = nativeIconText(text)
        val fontSize = hint?.fontSize ?: scaled(size, profile)
        val nativeFontSize = if (renderedText.isNotEmpty() && renderedText.codePointAt(0) > 0xFFFF) -fontSize else fontSize
        return label(
            parent,
            renderedText,
            hint?.textColor ?: color,
            nativeFontSize,
            hintedAlign(hint, align),
            hint?.x ?: x,
            hint?.y ?: y,
        )
    }

    private fun hintedIconWidgetLabel(
        parent: Long,
        id: String,
        text: String,
        color: Int,
        size: Int,
        profile: HasperSchemaV2.DisplayProfile,
        hint: YamlWidgetSpec?,
        align: Int,
        x: Int,
        y: Int,
    ): Long = hintedIconLabel(parent, text, color, size, profile, hint, align, x, y)
        .also { NativeBridge.layoutSetWidgetId(it, id) }

    private fun hintedAlign(hint: YamlWidgetSpec?, fallback: Int): Int =
        hint?.align ?: if (hint == null) fallback else 0

    private fun nativeIconText(text: String): String = when (text) {
        "\uF53F" -> String(Character.toChars(0xF03D8))
        else -> text
    }

    private fun iconLabel(
        parent: Long,
        text: String,
        color: Int,
        size: Int,
        profile: HasperSchemaV2.DisplayProfile,
        align: Int,
        x: Int,
        y: Int,
    ): Long {
        val scaledSize = scaled(size, profile)
        val fontSize = if (text.isNotEmpty() && text.codePointAt(0) > 0xFFFF) -scaledSize else scaledSize
        return label(parent, text, color, fontSize, align, x, y)
    }

    private fun iconWidgetLabel(
        parent: Long,
        id: String,
        text: String,
        color: Int,
        size: Int,
        profile: HasperSchemaV2.DisplayProfile,
        align: Int,
        x: Int,
        y: Int,
    ): Long = iconLabel(parent, text, color, size, profile, align, x, y)
        .also { NativeBridge.layoutSetWidgetId(it, id) }

    private fun scaled(size: Int, profile: HasperSchemaV2.DisplayProfile): Int =
        (size * profile.fontScale).toInt().coerceAtLeast(10)

    private fun YamlWidgetSpec.withoutContentStyle(): YamlWidgetSpec =
        copy(textColor = null, text = null)

    private fun YamlBoxSpec.asWidgetSpec(): YamlWidgetSpec =
        YamlWidgetSpec(
            x = x,
            y = y,
            width = width,
            height = height,
            radius = radius,
            backgroundColor = backgroundColor,
        )

    private fun iconColor(type: HasperSchemaV2.ControlType): Int = when (type) {
        HasperSchemaV2.ControlType.LIGHT -> YELLOW
        HasperSchemaV2.ControlType.SCENE -> PURPLE
        HasperSchemaV2.ControlType.MEDIA -> BLUE
        HasperSchemaV2.ControlType.CLIMATE -> RED
        else -> MUTED
    }

    private fun menuIconColor(key: String): Int = when (key) {
        "lights", "energy" -> YELLOW
        "climate" -> RED
        "media" -> BLUE
        "security" -> ACCENT
        "postbox" -> PAPER
        else -> MUTED
    }

    companion object {
        private const val CATEGORY_PAGE_SIZE = 8
        private const val SCENE_PAGE_SIZE = 5
        private const val BLACK = 0x000000
        private const val CARD = 0x1C1C1E
        private const val OUTSIDE_CARD = 0x17232D
        private const val ICON_IDLE = 0x3A3A3C
        private const val WHITE = 0xFFFFFF
        private const val MUTED = 0x8E8E93
        private const val ACCENT = 0x30D158
        private const val YELLOW = 0xFFD60A
        private const val PURPLE = 0xBF5AF2
        private const val BLUE = 0x5AC8FA
        private const val RED = 0xFF3B30
        private const val RED_STATUS = 0xFF453A
        private const val ORANGE = 0xFF9F0A
        private const val PAPER = 0xC8B89A
        private val LIGHT_ROOM_ORDER = listOf(
            "bedroom", "altan", "bathroom", "hall", "guestroom", "office", "kitchen", "foyer",
            "guest_wc", "entrance", "living", "cinema", "laundry", "hobby", "garage",
        )
    }

    private data class CategoryDefinition(
        val key: String,
        val title: String,
        val icon: String,
        val items: List<CategoryItem>,
    ) {
        fun pageId(index: Int) = "page_category_${key}_$index"
    }

    private data class CategoryItem(
        val name: String,
        val icon: String,
        val color: Int,
        val entities: List<String>,
        val typeHint: String? = null,
        val control: HasperSchemaV2.Control? = null,
        val typeHints: List<String> = emptyList(),
        val outside: Boolean = false,
        val format: String? = null,
        val group: Boolean = false,
        val heading: String? = null,
    )
}
