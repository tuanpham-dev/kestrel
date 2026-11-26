package app.kestrel.linux

import app.kestrel.linux.net.LocalNetwork
import app.kestrel.linux.net.LocalNetwork.Ask
import org.junit.Assert.assertEquals
import org.junit.Test

/** When a desktop start asks for the local-network permission. */
class LocalNetworkTest {
    @Test fun android17NeitherGrantedNorAskedAsks() {
        assertEquals(Ask.ASK, LocalNetwork.decide(37, granted = false, askedBefore = false))
        assertEquals(Ask.ASK, LocalNetwork.decide(38, granted = false, askedBefore = false))
    }

    @Test fun grantedDoesNotAsk() {
        assertEquals(Ask.NO, LocalNetwork.decide(37, granted = true, askedBefore = false))
    }

    @Test fun askedBeforeDoesNotAskAgain() {
        assertEquals(Ask.NO, LocalNetwork.decide(37, granted = false, askedBefore = true))
    }

    @Test fun earlierAndroidNeverAsks() {
        for (sdk in 31..36) {
            assertEquals("sdk $sdk", Ask.NO, LocalNetwork.decide(sdk, granted = false, askedBefore = false))
            assertEquals("sdk $sdk", Ask.NO, LocalNetwork.decide(sdk, granted = true, askedBefore = true))
        }
    }
}
