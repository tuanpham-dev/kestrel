package app.kestrel.linux

import app.kestrel.linux.session.tailOf
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

/** The last lines of the guest's log are read from the end of the file: a huge log is never loaded whole. */
class LogTailTest {
    private fun file(text: String) = File.createTempFile("session", ".log").apply { deleteOnExit(); writeText(text) }

    @Test fun lastFourNonEmptyLines() {
        assertEquals("c\nd\ne\nf", tailOf(file("a\nb\n c \n\nd\ne\nf\n")))
    }

    @Test fun aHugeLogOnlyGivesItsEnd() {
        val f = file("x".repeat(5_000_000) + "\nfirst\nlast\n")
        assertEquals("first\nlast", tailOf(f, 1024))
    }

    @Test fun missingFileIsEmpty() {
        assertEquals("", tailOf(File("/nonexistent/session.log")))
    }
}
