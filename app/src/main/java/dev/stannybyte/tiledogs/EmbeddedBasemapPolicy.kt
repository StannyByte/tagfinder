package dev.stannybyte.tiledogs

import android.content.Context
import android.util.Log
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import org.maplibre.android.MapLibre
import org.maplibre.android.log.Logger
import org.maplibre.android.module.http.HttpRequestUtil
import org.maplibre.android.offline.OfflineManager
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Separate optional basemap consent. No owner session ID, photos, names,
 * location permissions or coordinates sent as marker payloads; tile URLs do
 * reveal the map area being viewed. No rendering requests while tab paused. */
/** Only fixed codes enter logcat; no SDK messages, URLs, coordinates, IDs or
 * arbitrary exception data. QA can distinguish bootstrap, HTTP and rendering. */
internal enum class BasemapStage {
    SDK_START, SDK_READY, SDK_FAILED, HTTP_READY, HTTP_SETUP_FAILED,
    CACHE_READY, CACHE_FAILED, SESSION_FAILED, STYLE_REQUESTED, STYLE_READY,
    STYLE_FAILED, MAP_RENDERED, MAP_TIMEOUT, ORIGIN_REJECTED, HTTP_FAILED
}

internal object BasemapBootstrap {
    /** First initialise the SDK, then touch HttpRequestUtil. Its companion
     * implementation computes the user agent using MapLibre application context. */
    fun run(initSdk: () -> Unit, installHttp: () -> Unit) {
        initSdk()
        installHttp()
    }
}

internal object EmbeddedBasemapPolicy {
    fun stage(code: BasemapStage) { Log.i("TagFinderMap", code.name) }
    // Bundled, reviewed Bright-derived style: same cartography/resources,
    // a readable dark palette instead of the low-contrast legacy Dark Matter
    // endpoint. Local asset loads only after separate basemap consent.
    const val DARK_STYLE = "asset://tagfinder-dark-style.json"
    const val LIGHT_STYLE = "https://tiles.openfreemap.org/styles/bright"
    fun style(dark: Boolean) = if (dark) DARK_STYLE else LIGHT_STYLE
    private val active = AtomicBoolean(false)
    private var initialized = false

    private fun prefs(context: Context) =
        context.getSharedPreferences("tag-finder-basemap", Context.MODE_PRIVATE)

    fun consent(context: Context): Boolean = prefs(context).getBoolean("enabled", false)

    fun setConsent(context: Context, enabled: Boolean): Boolean {
        if (!enabled) stopRequests()
        return prefs(context).edit().putBoolean("enabled", enabled).commit()
    }

    private val client = OkHttpClient.Builder()
        .cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val request = chain.request()
            val url = request.url
            if (!active.get() || !MapTileOriginPolicy.permits(url.scheme, url.host, url.port, request.method,
                    url.username.isNotEmpty() || url.password.isNotEmpty())) {
                if (active.get()) stage(BasemapStage.ORIGIN_REJECTED)
                throw IOException("Basemap access not permitted")
            }
            try {
                chain.proceed(request.newBuilder()
                    .header("User-Agent", "TagFinder-Android/embedded-map")
                    .removeHeader("Cookie").removeHeader("Authorization").removeHeader("Referer").build())
                    .also { if (active.get() && !it.isSuccessful && it.code != 304) stage(BasemapStage.HTTP_FAILED) }
            } catch (error: IOException) {
                if (active.get()) stage(BasemapStage.HTTP_FAILED)
                throw error
            }
        }
        .addNetworkInterceptor { chain ->
            if (!active.get()) throw IOException("Basemap is not visible")
            chain.proceed(chain.request())
        }.build()

    /** Main-thread only. The SDK is not booted before explicit consent,
     * except to erase an existing cache. Never retain ambient tiles on disk. */
    fun initialize(context: Context, ready: (Boolean) -> Unit) {
        var failure = BasemapStage.SDK_FAILED
        try {
            Logger.setVerbosity(Logger.NONE)
            BasemapBootstrap.run(initSdk = {
                if (!initialized) {
                    stage(BasemapStage.SDK_START)
                    MapLibre.getInstance(context.applicationContext)
                    initialized = true
                    stage(BasemapStage.SDK_READY)
                }
            }, installHttp = {
                failure = BasemapStage.HTTP_SETUP_FAILED
                // HttpRequestImpl's static user-agent initialiser requires the
                // MapLibre app context. No style/view exists at this point.
                HttpRequestUtil.setLogEnabled(false)
                HttpRequestUtil.setPrintRequestUrlOnFailure(false)
                HttpRequestUtil.setOkHttpClient(client)
                stage(BasemapStage.HTTP_READY)
            })
            failure = BasemapStage.CACHE_FAILED
            OfflineManager.getInstance(context.applicationContext)
                .setMaximumAmbientCacheSize(0, object : OfflineManager.FileSourceCallback {
                    override fun onSuccess() {
                        stage(BasemapStage.CACHE_READY)
                        ready(true)
                    }
                    override fun onError(message: String) {
                        stage(BasemapStage.CACHE_FAILED)
                        ready(false)
                    }
                })
        } catch (_: Exception) { stage(failure); ready(false) }
        catch (_: LinkageError) { stage(failure); ready(false) }
    }

    fun startRequests(context: Context) {
        active.set(consent(context))
    }

    fun stopRequests() {
        active.set(false)
        client.dispatcher.cancelAll()
    }

    /** Clear the separate SDK ambient cache after disabling; errors are
     * collapsed to a generic UI state and never reveal resource URLs. */
    fun clear(context: Context, complete: (Boolean) -> Unit) {
        stopRequests()
        initialize(context) { initializedSuccessfully ->
            if (!initializedSuccessfully) { complete(false); return@initialize }
            try {
                OfflineManager.getInstance(context.applicationContext)
                    .clearAmbientCache(object : OfflineManager.FileSourceCallback {
                        override fun onSuccess() = complete(true)
                        override fun onError(message: String) = complete(false)
                    })
            } catch (_: Exception) { complete(false) }
        }
    }
}
