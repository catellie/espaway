package se.petersson.hasper

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

class YamlVisualSpecTest {
    @Test
    fun preservesNestedRoomGeometryAndTypography() {
        val spec = parse(
            """
            lvgl:
              pages:
                - id: page_home
                  widgets:
                    - obj:
                        id: room_grid
                        x: 0
                        y: 42
                        widgets:
                          - label: { text: "Uppe", x: 16, y: 0, text_font: roboto_14 }
                          - obj:
                              x: 10
                              y: 16
                              width: 86
                              height: 64
                              widgets:
                                - label: { id: home_icon_bedroom, text: "bed", align: TOP_MID, y: 5, text_font: roboto_18 }
                                - label: { id: home_temp_bedroom, text: "-", align: LEFT_MID, x: 8, y: 1, text_font: roboto_14 }
            """.trimIndent(),
        )

        val icon = assertNotNull(spec.widget("home_icon_bedroom"))
        assertEquals(10, icon.parent?.x)
        assertEquals(58, icon.parent?.y)
        assertEquals(86, icon.parent?.width)
        assertEquals(64, icon.parent?.height)
        assertEquals(18, icon.fontSize)

        val temperature = assertNotNull(spec.widget("home_temp_bedroom"))
        assertEquals(14, temperature.fontSize)
        assertEquals(8, temperature.x)
        assertEquals(1, temperature.y)

        val section = assertNotNull(spec.label("Uppe"))
        assertEquals(16, section.absoluteX)
        assertEquals(42, section.absoluteY)
    }

    @Test
    fun preservesTopPagerGeometryAndChildLabels() {
        val spec = parse(
            """
            lvgl:
              style_definitions:
                - id: card
                  radius: 12
              pages:
                - id: page_category
                  widgets:
                    - label: { id: category_header_icon, text: "lamp", x: 64, y: 18, text_font: roboto_24 }
                    - label: { id: category_title, text: "Lampor", x: 96, y: 14, width: 238, text_font: roboto_28 }
                    - obj:
                        id: category_previous
                        x: 340
                        y: 10
                        width: 44
                        height: 40
                        styles: card
                        widgets:
                          - label: { text: "<", align: CENTER, text_font: roboto_18 }
                    - label: { id: category_page_number, text: "1 / 5", x: 384, y: 22, width: 40, text_align: CENTER, text_font: roboto_14 }
                    - obj:
                        id: category_next
                        x: 424
                        y: 10
                        width: 44
                        height: 40
                        widgets:
                          - label: { text: ">", align: CENTER, text_font: roboto_18 }
            """.trimIndent(),
        )

        val title = assertNotNull(spec.widget("category_title"))
        assertEquals(96, title.x)
        assertEquals(28, title.fontSize)

        val previous = assertNotNull(spec.widget("category_previous"))
        assertEquals(340, previous.x)
        assertEquals(44, previous.width)
        assertEquals(12, previous.radius)
        assertEquals("<", previous.childLabels.single().text)
        assertEquals(18, previous.childLabels.single().fontSize)

        val pageNumber = assertNotNull(spec.widget("category_page_number"))
        assertEquals(384, pageNumber.x)
        assertEquals(40, pageNumber.width)
        assertEquals(2, pageNumber.textAlign)
        assertEquals(14, pageNumber.fontSize)

        assertEquals(424, assertNotNull(spec.widget("category_next")).x)
    }

    @Test
    fun menuSummaryRetainsItsCompactCardGeometry() {
        val spec = parse(
            """
            lvgl:
              pages:
                - id: page_home
                  widgets:
                    - obj:
                        id: home_menu_badge
                        x: 298
                        y: 8
                        width: 82
                        height: 36
                        bg_color: 0x123456
                        radius: 9
                        widgets:
                          - label: { id: home_menu_label, text: "Enheter", align: CENTER, text_color: 0xFFFFFF, text_font: roboto_14 }
                - id: page_menu
                  widgets:
                    - label: { id: menu_title, text: "Enheter", x: 64, y: 10, text_color: 0x30D158, text_font: roboto_24 }
                    - obj:
                        x: 12
                        y: 270
                        width: 456
                        height: 38
                        widgets:
                          - label: { text: "mail", x: 18, align: LEFT_MID, text_font: roboto_24 }
                          - label: { text: "Postlåda", x: 60, align: LEFT_MID, text_font: roboto_18 }
                          - label: { id: menu_postbox_summary, text: "-", x: -18, align: RIGHT_MID, text_font: roboto_14 }
            """.trimIndent(),
        )

        val summary = assertNotNull(spec.widget("menu_postbox_summary"))
        assertEquals(-18, summary.x)
        assertEquals(12, summary.parent?.x)
        assertEquals(270, summary.parent?.y)
        assertEquals(456, summary.parent?.width)
        assertEquals(38, summary.parent?.height)
        val homeLabel = assertNotNull(spec.widget("home_menu_label"))
        assertEquals(9, homeLabel.align)
        assertEquals(14, homeLabel.fontSize)
        assertEquals(0xFFFFFF, homeLabel.textColor)
        assertEquals(9, homeLabel.parent?.radius)
        assertEquals(0x123456, homeLabel.parent?.backgroundColor)
        val menuTitle = assertNotNull(spec.widget("menu_title"))
        assertEquals("Enheter", menuTitle.text)
        assertEquals(10, menuTitle.y)
        assertEquals(64, menuTitle.x)
        assertEquals(24, menuTitle.fontSize)
        assertEquals(0x30D158, menuTitle.textColor)
    }

    private fun parse(source: String): YamlVisualSpec {
        val yaml = Yaml(SafeConstructor(LoaderOptions()))
        val root = yaml.load<Map<String, Any>>(source)
        return YamlVisualSpec.from(
            root,
            mapOf(
                "roboto_14" to 14,
                "roboto_18" to 18,
                "roboto_24" to 24,
                "roboto_28" to 28,
            ),
        )
    }
}
