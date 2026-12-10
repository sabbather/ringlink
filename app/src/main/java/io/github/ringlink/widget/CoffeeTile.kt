package io.github.ringlink.widget

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import io.github.ringlink.upload.CoffeeLog

/** Kafelek Quick Settings: jedno dotknięcie = zalogowanie kawy (jak gest, którego ring nie ma). */
class CoffeeTile : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = Tile.STATE_INACTIVE
            label = "Kawa"
            subtitle = "Zapisz wypitą kawę"
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        CoffeeLog.log(applicationContext)
        qsTile?.apply {
            subtitle = "Zapisano"
            updateTile()
        }
    }
}
