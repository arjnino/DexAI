package com.example.dexai.agent

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast

/**
 * Quick Settings Tile providing one-tap emergency Stop from anywhere on the phone or DeX taskbar.
 */
class DexAIKillTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = if (isAgentRunningProvider()) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = if (isAgentRunningProvider()) "Stop DexAI" else "DexAI Idle"
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        onKillRequested?.invoke()
        Toast.makeText(this, "DexAI emergency stop triggered", Toast.LENGTH_SHORT).show()
        qsTile?.apply {
            state = Tile.STATE_INACTIVE
            label = "DexAI Stopped"
            updateTile()
        }
    }

    companion object {
        @Volatile
        var isAgentRunningProvider: () -> Boolean = { false }

        @Volatile
        var onKillRequested: (() -> Unit)? = null
    }
}
