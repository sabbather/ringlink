package io.github.ringlink.widget

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import io.github.ringlink.R
import io.github.ringlink.ble.RingService

/** Kafelek Quick Settings: ściąga historię z pierścienia bez otwierania aplikacji. */
class SyncTile : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        val running = RingService.instance != null
        qsTile?.apply {
            state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = getString(R.string.tile_sync)
            subtitle = getString(if (running) R.string.tile_sync_connected else R.string.tile_sync_off)
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        runCatching { RingService.start(applicationContext, RingService.ACTION_SYNC) }
        qsTile?.apply {
            state = Tile.STATE_ACTIVE
            label = getString(R.string.tile_sync)
            subtitle = getString(R.string.tile_sync_running)
            updateTile()
        }
    }
}
