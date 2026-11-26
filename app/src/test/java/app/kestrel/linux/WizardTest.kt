package app.kestrel.linux

import app.kestrel.linux.create.NameFill
import app.kestrel.linux.create.WizardActivity
import org.junit.Assert.assertEquals
import org.junit.Test

/** The wizard's name autofill (org.json is not available in JVM unit tests, so the index parser is checked on the device). */
class WizardTest {
    @Test fun suggestsDistroAndDesktop() {
        assertEquals("Fedora KDE Plasma", NameFill.suggest("Fedora", "KDE Plasma", emptyList()))
    }

    @Test fun duplicatesGetANumber() {
        assertEquals("Debian KDE Plasma 2", NameFill.suggest("Debian", "KDE Plasma", listOf("debian kde plasma")))
        assertEquals("Debian KDE Plasma 3", NameFill.suggest("Debian", "KDE Plasma", listOf("Debian KDE Plasma", "Debian KDE Plasma 2")))
    }

    @Test fun emptyOrFilledFieldFollowsTheChoices() {
        assertEquals("Fedora GNOME", NameFill.next("", "", "Fedora GNOME"))
        assertEquals("Fedora GNOME", NameFill.next("Fedora KDE Plasma", "Fedora KDE Plasma", "Fedora GNOME"))
    }

    @Test fun typedNameIsKept() {
        assertEquals("Work", NameFill.next("Work", "Fedora KDE Plasma", "Fedora GNOME"))
        // clearing the field fills again on the next choice
        assertEquals("Fedora GNOME", NameFill.next("", "Fedora KDE Plasma", "Fedora GNOME"))
    }

    @Test fun unknownDesktopKeysFallBackToXfceInsteadOfAnEmptyList() {
        assertEquals(listOf("xfce"), WizardActivity.offeredDesktops(emptySet()))
        assertEquals(listOf("xfce"), WizardActivity.offeredDesktops(setOf("mate", "cinnamon")))
        assertEquals(listOf("xfce", "gnome"), WizardActivity.offeredDesktops(setOf("gnome", "xfce", "mate")))
    }
}
