package se.petersson.hasper

import android.graphics.Bitmap

object NativeBridge {
    // ── Existing runtime methods ──
    external fun init(width: Int, height: Int)
    external fun timerHandler(): Boolean
    external fun flushToBitmap(bitmap: Bitmap)
    external fun touchEvent(x: Int, y: Int, pressed: Boolean)
    external fun updateStatusText(status: String)
    external fun updateEntityState(entityId: String, state: String)
    external fun updateEntityDisplayText(entityId: String, displayText: String)
    external fun pollAction(): String?
    external fun navigateBack(): Boolean
    external fun navigateNext()
    external fun navigatePrev()
    external fun layoutShowPage(pageId: String): Boolean
    external fun isInteractiveWidgetPressed(): Boolean
    external fun destroy()
    external fun resetLayout()

    // ── Layout builder methods (called from YamlLayoutParser) ──
    external fun layoutCreatePage(pageId: String, bgColor: Int)
    external fun layoutSetPageSkip(pageId: String)
    external fun layoutGetPageHandle(pageId: String): Long
    external fun layoutGetTopLayer(): Long
    external fun layoutCreateObj(
        parentHandle: Long, x: Int, y: Int, width: Int, height: Int,
        bgColor: Int, bgOpa: Int, radius: Int, borderWidth: Int, borderColor: Int,
        padAll: Int, align: Int
    ): Long
    external fun layoutCreateLabel(
        parentHandle: Long, text: String, textColor: Int,
        fontSize: Int, align: Int, x: Int, y: Int
    ): Long
    external fun layoutCreateLine(parentHandle: Long, color: Int, width: Int): Long
    external fun layoutSetLinePoints(handle: Long, xPoints: IntArray, yPoints: IntArray)
    external fun layoutSetGradient(handle: Long, gradColor: Int, gradDir: Int)
    external fun layoutSetFlex(handle: Long, flow: Int)
    external fun layoutSetGrid(handle: Long, columns: IntArray, rows: IntArray, padColumn: Int, padRow: Int)
    external fun layoutSetGridCell(handle: Long, colPos: Int, rowPos: Int, colSpan: Int, rowSpan: Int, colAlign: Int, rowAlign: Int)
    external fun layoutSetScrollbarOff(handle: Long)
    external fun layoutSetScrollable(handle: Long)
    external fun layoutSetWidth(handle: Long, width: Int)
    external fun layoutSetHeight(handle: Long, height: Int)
    external fun layoutSetFlexGrow(handle: Long, grow: Int)
    external fun layoutSetClickable(handle: Long)
    external fun layoutSetClickThrough(handle: Long)
    external fun layoutSetPageNav(handle: Long, pageId: String)
    external fun layoutSetPageParent(pageHandle: Long, pageId: String)
    external fun layoutSetLongPressPageNav(handle: Long, pageId: String)
    external fun layoutSetCubeNav(handle: Long, entityId: String)
    external fun layoutSetServiceAction(handle: Long, domain: String, service: String, entityId: String)
    external fun layoutSetLongPressAction(handle: Long, domain: String, service: String, entityId: String)
    external fun layoutSetWidgetAction(handle: Long, domain: String, service: String, entityId: String, dataKey: String, widgetType: Int)
    external fun layoutSetWidgetId(handle: Long, widgetId: String)
    external fun layoutBindEntityLabel(entityId: String, widgetId: String)
    external fun layoutBindEntityValue(entityId: String, widgetId: String)
    external fun layoutBindEntityButton(entityId: String, widgetId: String)
    external fun layoutBindEntityIcon(entityId: String, widgetId: String)
    external fun layoutBindEntityDot(entityId: String, widgetId: String)
    external fun layoutBindEntityActiveVisibility(entityId: String, widgetId: String)
    external fun layoutSetEntityTypeHint(entityId: String, typeHint: String)
    external fun layoutSetWidgetFormat(widgetId: String, format: String)
    external fun layoutSetMediaDisplayName(entityId: String, displayName: String)
    external fun layoutSetPadding(handle: Long, top: Int, bottom: Int, left: Int, right: Int)
    external fun layoutSetTextAlign(handle: Long, align: Int)
    external fun layoutSetHidden(handle: Long)
    external fun layoutShowWidget(widgetId: String)
    external fun layoutCreateBtnMatrix(
        parentHandle: Long, labels: Array<String>, actions: Array<String>,
        width: Int, height: Int, bgColor: Int, bgOpa: Int, align: Int,
        itemBgColor: Int, itemBgOpa: Int, itemTextColor: Int, itemFontSize: Int
    ): Long
    external fun layoutCreateCheckbox(
        parentHandle: Long, text: String, textColor: Int, checked: Boolean, align: Int
    ): Long
    external fun layoutCreateSlider(
        parentHandle: Long, value: Int, minValue: Int, maxValue: Int,
        width: Int, height: Int, indicatorColor: Int, knobColor: Int, align: Int
    ): Long
    external fun layoutCreateBar(
        parentHandle: Long, value: Int, minValue: Int, maxValue: Int,
        width: Int, height: Int, bgColor: Int, bgOpa: Int, indicatorColor: Int,
        align: Int, x: Int, y: Int
    ): Long
    external fun layoutCreateDropdown(
        parentHandle: Long, options: String, width: Int, textColor: Int, bgColor: Int,
        align: Int, fontSize: Int
    ): Long
    external fun layoutCreateRoller(
        parentHandle: Long, options: String, visibleRows: Int, textColor: Int, align: Int
    ): Long
    external fun layoutFinalize(homePageId: String)
    external fun layoutMarkAutoShow(widgetId: String)
    external fun updateWidgetText(widgetId: String, text: String)
    external fun updateWidgetValue(widgetId: String, value: Int)

    // ── Light popup ──
    external fun layoutSetLightPopupAction(handle: Long, entityId: String)

    // ── Media skip ──
    external fun layoutSetMediaSkipButton(handle: Long)

    // ── ESPAway config ──
    external fun layoutSetConfigString(key: String, value: String)
    external fun layoutSetConfigStringList(key: String, values: Array<String>)
    external fun layoutSetCubeMapping(side: Int, room: String, page: String)
}
