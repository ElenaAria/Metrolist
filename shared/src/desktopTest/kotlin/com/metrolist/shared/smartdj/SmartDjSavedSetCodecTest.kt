/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.smartdj

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Kept sets live only in this string, so a renamed field or enum entry would lose them without an error. */
class SmartDjSavedSetCodecTest {
    private val stored =
        """
        [{"id":4,"name":"Friday","songs":[
          {"song":{"id":"a","title":"First","thumbnail":null,"artists":[{"id":null,"name":"One"}],"album":null,"duration":200},
           "audioId":"a","mix":{"style":"BLEND","mixOutMs":80812,"latestOutMs":80812,"fadeMs":15128,"cueInMs":24650,
           "tempo":1.02,"matchedIncomingBpm":126.5,"reasons":["LEAVES_AFTER_PEAK","MID_SONG_ENTRY"],"genre":"ELECTRONIC",
           "loopMs":7560,"incomingGain":0.8,"echoOut":true,"echoDelayMs":354,"outgoingKey":{"tonic":9,"minor":true},
           "incomingKey":{"tonic":0,"minor":false},"swap":{"at":0.75,"beat":0.03},"landingMs":36000,"landingKind":"PEAK"}},
          {"song":{"id":"b","title":"Second","thumbnail":null,"artists":[],"album":null},"audioId":"c"}]},
         {"from":"a later version"}]
        """.trimIndent()

    @Test
    fun readsStoredSetsAndKeepsTheOnesItCannotRead() {
        val set = SmartDjSavedSetCodec.decode(stored).single()
        val (first, second) = set.songs
        val mix = first.mix!!
        assertEquals("Friday" to "First", set.name to first.song.title)
        assertEquals(Triple(SmartDjTransitionStyle.BLEND, 80_812L, 24_650L), Triple(mix.style, mix.mixOutMs, mix.cueInMs))
        assertEquals(SmartDjSwap(0.75f, 0.03f), mix.swap)
        assertEquals(1.02 to 36_000L, mix.tempo to mix.landingMs)
        assertEquals("c" to null, second.audioId to second.mix)

        val changed = SmartDjSavedSetCodec.remove(SmartDjSavedSetCodec.add(stored, set.copy(id = 5)), 4)
        assertEquals(listOf(5L), SmartDjSavedSetCodec.decode(changed).map { it.id })
        assertContains(changed, "a later version")
        assertTrue(SmartDjSavedSetCodec.decode("").isEmpty())
    }
}
