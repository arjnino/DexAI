package com.example.dexai.display

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class TargetDisplay(
    val displayId: Int,
    val name: String,
    val widthPx: Int,
    val heightPx: Int,
    val densityDpi: Int,
    val refreshRateHz: Float,
    val rotation: Int,
    val isDefaultPhone: Boolean,
    val isLikelyDexOrExternal: Boolean,
    val stateLabel: String
) {
    fun shortLabel(): String = if (isDefaultPhone) {
        "#$displayId Phone (${widthPx}×${heightPx})"
    } else {
        "#$displayId ${name.ifBlank { "External/DeX" }} (${widthPx}×${heightPx})"
    }

    fun observationTag(): String =
        "[displayId=$displayId • ${if (isDefaultPhone) "Phone" else "DeX/External: $name"} • ${widthPx}x${heightPx} @${refreshRateHz.toInt()}Hz]"
}

/**
 * Enumerates all attached displays via DisplayManager and reacts live when
 * Samsung DeX or an external monitor is plugged/unplugged.
 */
class DisplayTargetManager(context: Context) {

    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val _displays = MutableStateFlow<List<TargetDisplay>>(emptyList())
    val displays: StateFlow<List<TargetDisplay>> = _displays.asStateFlow()

    private val _selectedDisplayId = MutableStateFlow(Display.DEFAULT_DISPLAY)
    val selectedDisplayId: StateFlow<Int> = _selectedDisplayId.asStateFlow()

    private val listener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = refresh()
        override fun onDisplayRemoved(displayId: Int) {
            refresh()
            if (_selectedDisplayId.value == displayId) {
                _selectedDisplayId.value = Display.DEFAULT_DISPLAY
            }
        }
        override fun onDisplayChanged(displayId: Int) = refresh()
    }

    init {
        refresh()
        runCatching {
            displayManager.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
        }
    }

    fun refresh() {
        val list = runCatching {
            displayManager.displays
                .filterNotNull()
                .mapNotNull { d ->
                    runCatching {
                        val metrics = DisplayMetrics()
                        @Suppress("DEPRECATION")
                        d.getRealMetrics(metrics)
                        val isDefault = d.displayId == Display.DEFAULT_DISPLAY
                        val state = when (d.state) {
                            Display.STATE_ON -> "ON"
                            Display.STATE_OFF -> "OFF"
                            Display.STATE_DOZE -> "DOZE"
                            Display.STATE_DOZE_SUSPEND -> "DOZE_SUSPEND"
                            else -> "STATE_${d.state}"
                        }
                        val safeName = d.name?.takeIf { it.isNotBlank() }
                            ?: if (isDefault) "Built-in Screen" else "Display ${d.displayId}"
                        val lowerName = safeName.lowercase()
                        val likelyDex = !isDefault || "dex" in lowerName || "desktop" in lowerName || "hdmi" in lowerName
                        val safeHz = d.refreshRate.takeIf { it.isFinite() && it > 0f } ?: 60f
                        TargetDisplay(
                            displayId = d.displayId,
                            name = safeName,
                            widthPx = metrics.widthPixels.coerceAtLeast(1),
                            heightPx = metrics.heightPixels.coerceAtLeast(1),
                            densityDpi = metrics.densityDpi.coerceAtLeast(120),
                            refreshRateHz = safeHz,
                            rotation = d.rotation,
                            isDefaultPhone = isDefault,
                            isLikelyDexOrExternal = likelyDex,
                            stateLabel = state
                        )
                    }.getOrNull()
                }
                .distinctBy { it.displayId }
                .sortedBy { it.displayId }
        }.getOrDefault(emptyList())

        _displays.value = if (list.isEmpty()) {
            listOf(
                TargetDisplay(
                    displayId = Display.DEFAULT_DISPLAY,
                    name = "Built-in Screen",
                    widthPx = 1080,
                    heightPx = 2400,
                    densityDpi = 420,
                    refreshRateHz = 60f,
                    rotation = 0,
                    isDefaultPhone = true,
                    isLikelyDexOrExternal = false,
                    stateLabel = "ON"
                )
            )
        } else list
    }

    fun selectDisplay(displayId: Int) {
        if (_displays.value.any { it.displayId == displayId }) {
            _selectedDisplayId.value = displayId
        }
    }

    fun currentTarget(): TargetDisplay =
        _displays.value.firstOrNull { it.displayId == _selectedDisplayId.value }
            ?: _displays.value.first()

    fun release() {
        runCatching { displayManager.unregisterDisplayListener(listener) }
    }
}
