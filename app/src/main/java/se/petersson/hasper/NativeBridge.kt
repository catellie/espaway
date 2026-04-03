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
    external fun pollAction(): String?
    external fun navigateBack(): Boolean
    external fun destroy()
    external fun resetLayout()

    // ── Layout builder methods (called from YamlLayoutParser) ──
    external fun layoutCreatePage(pageId: String, bgColor: Int)
    external fun layoutGetPageHandle(pageId: String): Long
    external fun layoutCreateObj(
        parentHandle: Long, x: Int, y: Int, width: Int, height: Int,
        bgColor: Int, bgOpa: Int, radius: Int, borderWidth: Int, borderColor: Int,
        padAll: Int, align: Int
    ): Long
    external fun layoutCreateLabel(
        parentHandle: Long, text: String, textColor: Int,
        fontSize: Int, align: Int, x: Int, y: Int
    ): Long
    external fun layoutSetGradient(handle: Long, gradColor: Int, gradDir: Int)
    external fun layoutSetFlex(handle: Long, flow: Int)
    external fun layoutSetGrid(handle: Long, columns: IntArray, rows: IntArray, padColumn: Int, padRow: Int)
    external fun layoutSetGridCell(handle: Long, colPos: Int, rowPos: Int, colSpan: Int, rowSpan: Int, colAlign: Int, rowAlign: Int)
    external fun layoutSetScrollbarOff(handle: Long)
    external fun layoutSetScrollable(handle: Long)
    external fun layoutSetClickable(handle: Long)
    external fun layoutSetPageNav(handle: Long, pageId: String)
    external fun layoutSetServiceAction(handle: Long, domain: String, service: String, entityId: String)
    external fun layoutSetWidgetId(handle: Long, widgetId: String)
    external fun layoutBindEntityLabel(entityId: String, widgetId: String)
    external fun layoutBindEntityButton(entityId: String, widgetId: String)
    external fun layoutBindEntityIcon(entityId: String, widgetId: String)
    external fun layoutBindEntityDot(entityId: String, widgetId: String)
    external fun layoutSetEntityTypeHint(entityId: String, typeHint: String)
    external fun layoutSetWidgetFormat(widgetId: String, format: String)
    external fun layoutSetMediaDisplayName(entityId: String, displayName: String)
    external fun layoutSetPadding(handle: Long, top: Int, bottom: Int, left: Int, right: Int)
    external fun layoutSetTextAlign(handle: Long, align: Int)
    external fun layoutSetHidden(handle: Long)
    external fun layoutShowWidget(widgetId: String)
    external fun layoutFinalize(homePageId: String)
    external fun updateWidgetText(widgetId: String, text: String)
}
