package app.lianxu.independent

import android.app.Activity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.ServiceWorkerController
import android.webkit.WebView
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class BrowserRendererDeviceTest {
    @get:Rule(order=0) val fixture=MockChatFixture()
    @get:Rule(order=1) val activity=ActivityScenarioRule(MainActivity::class.java)

    /** Verify the actual system view and a real renderer termination separately from scheduler policy tests. */
    @SdkSuppress(minSdkVersion=29)
    @Test fun systemViewDisablesAmbientAccessAndNotifiesHostOnRendererExit(): Unit = runBlocking {
        val wire=PublicWebTransport(OkHttpClient.Builder().addInterceptor { chain ->
            val doc="<style>body.guarded [data-note=private]{display:none}</style><body class='guarded'><main id='entry'></main><div class='private' data-note='private'></div>"+
                "<script>document.getElementById('entry').textContent='公开活动已开始';document.querySelector('.private').textContent='不可见的文字';</script>"
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(doc.toResponseBody("text/html".toMediaType())).build()
        }.build())
        val engine=SystemBrowserPageRenderer(wire)
        val gone=CompletableDeferred<Unit>()
        lateinit var host: Activity
        activity.scenario.onActivity { host=it }
        try {
            val result=withTimeout(15_000) { engine.render(host,"https://public.example.org/read",{true},{}){gone.complete(Unit)} }
            assertEquals("公开活动已开始",result.text)
            activity.scenario.onActivity {
                val parent=it.findViewById<ViewGroup>(android.R.id.content)
                val web=(0 until parent.childCount).map(parent::getChildAt).filterIsInstance<WebView>().single()
                assertTrue(web.settings.blockNetworkLoads)
                assertFalse(web.settings.allowFileAccess)
                assertFalse(web.settings.allowContentAccess)
                assertFalse(web.settings.domStorageEnabled)
                assertFalse(CookieManager.getInstance().acceptCookie())
                assertFalse(CookieManager.getInstance().acceptThirdPartyCookies(web))
                assertTrue(ServiceWorkerController.getInstance().serviceWorkerWebSettings.blockNetworkLoads)
                assertTrue(requireNotNull(web.webViewRenderProcess).terminate())
            }
            withTimeout(10_000) { gone.await() }
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { engine.destroy() }
        }
        activity.scenario.onActivity {
            val parent=it.findViewById<ViewGroup>(android.R.id.content)
            assertFalse((0 until parent.childCount).map(parent::getChildAt).any { child -> child is WebView })
        }
    }
}
