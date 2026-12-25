package app.cmuxpocket

import org.junit.Assert.*
import org.junit.Test

class NotifKindTest {
    @Test fun defaultsOnlyCompletionWaitingStuck() {
        assertEquals(
            setOf(NotifKind.COMPLETION, NotifKind.WAITING, NotifKind.STUCK),
            NotifKind.entries.filter { it.defaultOn }.toSet(),
        )
    }

    @Test fun defaultsFilterCategories() {
        val defaults: (NotifKind) -> Boolean = { it.defaultOn }
        assertEquals(NotifKind.WAITING, needsMeNotifKind("waiting", defaults))
        assertEquals(NotifKind.STUCK, needsMeNotifKind("stuck", defaults))
        assertNull(needsMeNotifKind("done", defaults))
        assertNull(needsMeNotifKind("long", defaults))
        assertNull(needsMeNotifKind("other", defaults))
        assertNull(needsMeNotifKind(null, defaults))
    }

    @Test fun switchesDecideWhatPosts() {
        val on = setOf(NotifKind.STUCK, NotifKind.LONG)
        assertEquals(NotifKind.STUCK, needsMeNotifKind("stuck") { it in on })
        assertNull(needsMeNotifKind("done") { true })
        assertEquals(NotifKind.LONG, needsMeNotifKind("long") { it in on })
        assertNull(needsMeNotifKind("waiting") { it in on })
    }

    @Test fun channelsAndKeysAreDistinctAndNotLegacy() {
        val ids = NotifKind.entries.map { it.channelId }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(NotifKind.entries.size, NotifKind.entries.map { it.prefKey }.toSet().size)
        assertTrue(ids.none { it in NotifKind.legacyChannelIds })
    }
}
