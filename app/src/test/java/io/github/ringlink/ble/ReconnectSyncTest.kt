package io.github.ringlink.ble

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Kiedy po powrocie pierścienia ściągać historię od razu, a kiedy poczekać na zwykły cykl. */
class ReconnectSyncTest {

    @Test fun `a ring back after a long absence syncs at once`() {
        assertTrue(reconnectSyncWanted(awayMs = 5 * 60_000L, sinceSyncMs = 3 * 60 * 60_000L))
        assertTrue(reconnectSyncWanted(awayMs = 8 * 60 * 60_000L, sinceSyncMs = 3 * 60 * 60_000L))
    }

    @Test fun `a short dropout does not trigger a sync`() {
        assertFalse(reconnectSyncWanted(awayMs = 4 * 60_000L, sinceSyncMs = 3 * 60 * 60_000L))
        assertFalse(reconnectSyncWanted(awayMs = 30_000L, sinceSyncMs = 3 * 60 * 60_000L))
    }

    @Test fun `the first contact after a start syncs only when the last sync is old`() {
        assertTrue(reconnectSyncWanted(awayMs = null, sinceSyncMs = 61 * 60_000L))
        // A sync a moment ago already covered the history the ring carries.
        assertFalse(reconnectSyncWanted(awayMs = null, sinceSyncMs = 59 * 60_000L))
        assertFalse(reconnectSyncWanted(awayMs = null, sinceSyncMs = 10 * 60_000L))
    }

    @Test fun `two syncs never run back to back`() {
        assertFalse(reconnectSyncWanted(awayMs = 60 * 60_000L, sinceSyncMs = 60_000L))
        assertTrue(reconnectSyncWanted(awayMs = 60 * 60_000L, sinceSyncMs = 2 * 60_000L))
    }

    @Test fun `at night history syncs only after a long absence`() {
        // Godziny ciszy: sam odczyt historii po dłuższym rozstaniu, bez pomiaru PPG.
        assertTrue(reconnectSyncWanted(awayMs = 31 * 60_000L, sinceSyncMs = 3 * 60 * 60_000L, quiet = true))
        assertTrue(reconnectSyncWanted(awayMs = 2 * 60 * 60_000L, sinceSyncMs = 3 * 60 * 60_000L, quiet = true))
        assertFalse(reconnectSyncWanted(awayMs = 10 * 60_000L, sinceSyncMs = 3 * 60 * 60_000L, quiet = true))
        // Pierwszy kontakt bez zmierzonej nieobecności nie budzi pierścienia w nocy.
        assertFalse(reconnectSyncWanted(awayMs = null, sinceSyncMs = 5 * 60 * 60_000L, quiet = true))
    }

    @Test fun `history older than half an hour is pulled on any reconnect`() {
        val now = 100 * 60 * 60_000L
        val lastSync = now - 3 * 60 * 60_000L
        // Nawet po krótkiej przerwie: ostatnia epoka ma już 31 min.
        assertTrue(staleHistoryWanted(now, lastSync, newestEpochAt = now - 31 * 60_000L))
        assertTrue(staleHistoryWanted(now, lastSync, newestEpochAt = null))
        // Świeża epoka nie wymaga dodatkowego syncu.
        assertFalse(staleHistoryWanted(now, lastSync, newestEpochAt = now - 10 * 60_000L))
        assertFalse(staleHistoryWanted(now, lastSync, newestEpochAt = now - 30 * 60_000L))
        // Dwa synci nie idą jeden za drugim.
        assertFalse(staleHistoryWanted(now, now - 60_000L, newestEpochAt = now - 2 * 60 * 60_000L))
        // Nocą decyduje tylko dłuższa nieobecność (reconnectSyncWanted).
        assertFalse(staleHistoryWanted(now, lastSync, newestEpochAt = now - 2 * 60 * 60_000L, quiet = true))
    }
}
