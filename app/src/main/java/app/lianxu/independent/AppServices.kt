package app.lianxu.independent

/** Production defaults. Instrumentation supplies isolated local mocks before Activity creation. */
internal object AppServices {
    @Volatile var weatherProvider:suspend (android.content.Context)->WeatherReading? = LocalWeatherSky::fetch
    @Volatile var releaseFeed: suspend () -> ReleaseManifest = { ReleaseFeed().fetch() }
    @Volatile var researchSource:ResearchSource?=null
    internal var voiceConnections=HttpsConnectionFactory { it.openConnection() as javax.net.ssl.HttpsURLConnection }
    internal var imageGenConnections=HttpsConnectionFactory { it.openConnection() as javax.net.ssl.HttpsURLConnection }
    internal var imageGenUrlConnections=HttpsConnectionFactory { it.openConnection() as javax.net.ssl.HttpsURLConnection }
    internal var imageGenDns:(String)->List<java.net.InetAddress> = { host -> java.net.InetAddress.getAllByName(host).toList() }
    @Volatile var createTextClient:()->TextChatClient={HttpsTextChatClient()}
    @Volatile var databaseName="lianxu.db"
    @Volatile var vaultNamespace="model-configs"
    @Volatile var companionClock:()->Long=System::currentTimeMillis
}
