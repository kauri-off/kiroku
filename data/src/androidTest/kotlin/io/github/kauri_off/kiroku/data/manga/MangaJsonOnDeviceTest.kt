package io.github.kauri_off.kiroku.data.manga

import io.github.kauri_off.kiroku.data.network.strictJsonObject
import io.github.kauri_off.kiroku.data.network.uniqueJsonObject
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class MangaJsonOnDeviceTest {
    @Test
    fun duplicateDecodedNamesAreCheckedWithinEachObject() {
        assertNotNull("""{"nested":[{"key":1},{"k\u0065y":2}]}""".uniqueJsonObject())
        assertNull("""{"nested":[{"key":1,"k\u0065y":2}]}""".uniqueJsonObject())
    }

    @Test
    fun matchesAdjacentTokensAcrossTheWholeObject() {
        assertNotNull(""" {"nested": [1, {"enabled": true}, null], "score": 0} """.strictJsonObject())
        assertNull(""" {"nested": [1, @null], "score": 0} """.strictJsonObject())
        assertNull(""" {"nested": [1], "score": 0} @ """.strictJsonObject())
    }
}
