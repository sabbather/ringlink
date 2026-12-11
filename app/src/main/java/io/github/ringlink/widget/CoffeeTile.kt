package io.github.ringlink.widget

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import io.github.ringlink.R
import io.github.ringlink.upload.CoffeeLog

/** Kafelek Quick Settings: jedno dotknięcie = zalogowanie kawy (jak gest, którego ring nie ma). */
class CoffeeTile : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = Tile.STATE_INACTIVE
            label = getString(R.string.tile_coffee)
            subtitle = getString(R.string.tile_coffee_subtitle)
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        CoffeeLog.log(applicationContext)
        qsTile?.apply {
            label = getString(R.string.tile_coffee)
            subtitle = getString(R.string.tile_coffee_done)
            updateTile()
        }
    }
}
