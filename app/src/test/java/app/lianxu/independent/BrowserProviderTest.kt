package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test

class BrowserProviderTest {
    @Test fun bothAndroidAndTheInstalledProviderMustSupportDynamicContent() {
        for (sdk in 26..28) assertFalse(browserVersionSupported(sdk,"145.0.7632.218"))
        for (version in listOf(null,"","unknown","124.0.6367.219","138.0.0.0"))
            assertFalse(browserVersionSupported(35,version))
        assertTrue(browserVersionSupported(29,"139.0.0.0"))
        assertTrue(browserVersionSupported(35,"145.0.7632.218"))
    }
}
