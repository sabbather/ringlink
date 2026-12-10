package io.github.ringlink.widget

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import io.github.ringlink.ble.RingService

/** Kafelek Quick Settings: ściąga historię z pierścienia bez otwierania aplikacji. */
class SyncTile : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = if (RingService.instance != null) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = "Sync"
            subtitle = if (RingService.instance != null) "Pierścień połączony" else "Usługa nie działa"
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        runCatching { RingService.start(applicationContext, RingService.ACTION_SYNC) }
        qsTile?.apply {
            state = Tile.STATE_ACTIVE
            subtitle = "Synchronizuję…"
            updateTile()
        }
    }
}
