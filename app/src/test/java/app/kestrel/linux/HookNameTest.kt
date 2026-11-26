package app.kestrel.linux

import app.kestrel.linux.window.isHookName
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HookNameTest {
    @Test fun plainNamesPass() {
        for (n in listOf("a", "notify-2", "x-y-z")) assertTrue(n, isHookName(n))
    }

    @Test fun anythingElseIsRefused() {
        for (n in listOf("", "../x", "a b", "A", "a;b", "a\nb", "a/b", "é")) assertFalse(n, isHookName(n))
    }
}
