package dev.stannybyte.tiledogs

import android.content.Context
import android.graphics.PointF
import android.graphics.RectF
import android.view.MotionEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point
import org.maplibre.geojson.Polygon
import kotlinx.coroutines.delay

private const val ACCURACY_SOURCE = "local-accuracy"
private const val MARKER_SOURCE = "local-items"
private const val SELECTED_SOURCE = "local-selection"
private const val MARKER_LAYER = "local-items-circle"
private const val SELECTED_LAYER = "local-selection-circle"

/** Embedded map only exists while its consented foreground tab is composed.
 * Existing safe report cards always remain usable if SDK/network is unavailable. */
@Composable
internal fun EmbeddedTileMap(
    pins: List<LocalMapPin>,
    selected: String?,
    focusRevision: Int,
    onSelect: (String) -> Unit,
    onRenderAvailable: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val dark = LocalAuroraDark.current
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestSelect by rememberUpdatedState(onSelect)
    var state by remember(dark) { mutableStateOf(MapRenderState.LOADING) }
    var mapSession by remember(dark) { mutableStateOf<EmbeddedMapSession?>(null) }
    LaunchedEffect(state, dark) {
        onRenderAvailable(state == MapRenderState.READY)
        if (state == MapRenderState.LOADING) {
            delay(12_000)
            if (state == MapRenderState.LOADING) {
                EmbeddedBasemapPolicy.stage(BasemapStage.MAP_TIMEOUT)
                state = MapRenderState.UNAVAILABLE
            }
        }
    }

    DisposableEffect(lifecycle,dark) {
        var disposed = false
        var session: EmbeddedMapSession? = null
        val observer = LifecycleEventObserver { _, _ ->
            session?.setForeground(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        }
        lifecycle.addObserver(observer)
        EmbeddedBasemapPolicy.initialize(context) { ok ->
            if (!disposed && ok && EmbeddedBasemapPolicy.consent(context)) {
                session = try {
                    EmbeddedMapSession(context, dark, { state = it }, { latestSelect(it) }).also {
                        mapSession = it
                        it.setForeground(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
                    }
                } catch (_: Exception) { EmbeddedBasemapPolicy.stage(BasemapStage.SESSION_FAILED); state = MapRenderState.UNAVAILABLE; null }
                catch (_: LinkageError) { EmbeddedBasemapPolicy.stage(BasemapStage.SESSION_FAILED); state = MapRenderState.UNAVAILABLE; null }
            } else if (!disposed) state = MapRenderState.UNAVAILABLE
        }
        onDispose {
            disposed = true
            lifecycle.removeObserver(observer)
            session?.destroy()
            EmbeddedBasemapPolicy.stopRequests()
            mapSession = null
        }
    }

    Box(modifier.clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface),
        contentAlignment = Alignment.Center) {
        val session = mapSession
        if (session != null) {
            key(session) { AndroidView(factory = { session.view }, modifier = Modifier.fillMaxSize(),
                update = { session.update(pins, selected, focusRevision) }) }
        }
        if (state != MapRenderState.READY) {
            Column(horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state == MapRenderState.LOADING) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Text(if (state == MapRenderState.LOADING) "Loading map…" else "Basemap unavailable",
                    color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp)
                if (state == MapRenderState.UNAVAILABLE) Text(
                    "Last reported locations are still available below.", color = Muted, fontSize = 12.sp)
            }
        }
    }
}

private enum class MapRenderState { LOADING, READY, UNAVAILABLE }

private class EmbeddedMapSession(
    context: Context,
    private val dark: Boolean,
    private val render: (MapRenderState) -> Unit,
    private val onSelect: (String) -> Unit,
) {
    val view = MapView(context, MapLibreMapOptions.createFromAttributes(context)
        .textureMode(true).attributionEnabled(true).logoEnabled(false)
        .compassEnabled(false).setPrefetchZoomDelta(0))
    private var map: MapLibreMap? = null
    private var started = false
    private var foreground = false
    private var destroyed = false
    private var styleRequested = false
    private var styleReady = false
    private var rendered = false
    private var latestPins: List<LocalMapPin> = emptyList()
    private var latestSelected: String? = null
    private var latestFocus = 0
    private var drawnPins: List<LocalMapPin> = emptyList()
    private var drawnSelected: String? = null
    private var appliedFocus: Int? = null

    init {
        view.onCreate(null)
        // Suppress the parent scrolling container's gesture interception for the
        // duration of a user map pan/pinch; map handles the touch itself.
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN ->
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.parent?.requestDisallowInterceptTouchEvent(false)
            }
            false
        }
        view.addOnDidFailLoadingMapListener {
            if (!destroyed && foreground) { rendered = false; EmbeddedBasemapPolicy.stage(BasemapStage.STYLE_FAILED); render(MapRenderState.UNAVAILABLE) }
        }
        view.addOnDidFinishRenderingMapListener { fully ->
            if (!destroyed && foreground && styleReady && fully && !rendered) {
                rendered = true
                EmbeddedBasemapPolicy.stage(BasemapStage.MAP_RENDERED)
                render(MapRenderState.READY)
            }
        }
        view.getMapAsync { available ->
            if (!destroyed) {
                map = available
                available.uiSettings.setRotateGesturesEnabled(false)
                available.uiSettings.setTiltGesturesEnabled(false)
                available.setPrefetchZoomDelta(0)
                available.addOnMapClickListener { coordinate ->
                    if (!foreground || destroyed || !styleReady) false else {
                        val point: PointF = available.projection.toScreenLocation(coordinate)
                        val tolerance = 28f * view.resources.displayMetrics.density
                        val hit = available.queryRenderedFeatures(
                            RectF(point.x - tolerance, point.y - tolerance, point.x + tolerance, point.y + tolerance),
                            SELECTED_LAYER, MARKER_LAYER).firstOrNull()?.getStringProperty("localId")
                        if (hit != null && latestPins.any { it.id == hit }) { onSelect(hit); true } else false
                    }
                }
                loadStyleIfVisible()
            }
        }
    }

    fun setForeground(visible: Boolean) {
        if (destroyed || foreground == visible) return
        foreground = visible
        if (visible) {
            EmbeddedBasemapPolicy.startRequests(view.context)
            if (!started) { view.onStart(); started = true }
            view.onResume()
            loadStyleIfVisible()
            draw()
        } else {
            EmbeddedBasemapPolicy.stopRequests()
            view.onPause()
            if (started) { view.onStop(); started = false }
        }
    }

    private fun loadStyleIfVisible() {
        val available = map ?: return
        if (!foreground || styleRequested || destroyed) return
        styleRequested = true
        EmbeddedBasemapPolicy.stage(BasemapStage.STYLE_REQUESTED)
        available.setStyle(EmbeddedBasemapPolicy.style(dark)) { style ->
            if (destroyed) return@setStyle
            try {
                style.addSource(GeoJsonSource(ACCURACY_SOURCE))
                style.addSource(GeoJsonSource(MARKER_SOURCE))
                style.addSource(GeoJsonSource(SELECTED_SOURCE))
                style.addLayer(FillLayer("local-accuracy-fill", ACCURACY_SOURCE).withProperties(
                    fillColor(android.graphics.Color.parseColor("#8E78FF")), fillOpacity(0.18f),
                    fillOutlineColor(android.graphics.Color.parseColor("#A99AFF"))))
                style.addLayer(CircleLayer(MARKER_LAYER, MARKER_SOURCE).withProperties(
                    circleColor(android.graphics.Color.parseColor("#6543EB")), circleRadius(9f),
                    circleStrokeColor(android.graphics.Color.WHITE), circleStrokeWidth(2f)))
                style.addLayer(CircleLayer(SELECTED_LAYER, SELECTED_SOURCE).withProperties(
                    circleColor(android.graphics.Color.parseColor("#A99AFF")), circleRadius(12f),
                    circleStrokeColor(android.graphics.Color.WHITE), circleStrokeWidth(3f)))
                styleReady = true
                EmbeddedBasemapPolicy.stage(BasemapStage.STYLE_READY)
                appliedFocus = null
                draw()
            } catch (_: Exception) { EmbeddedBasemapPolicy.stage(BasemapStage.STYLE_FAILED); render(MapRenderState.UNAVAILABLE) }
        }
    }

    fun update(pins: List<LocalMapPin>, selected: String?, focusRevision: Int) {
        latestPins = pins
        latestSelected = selected
        latestFocus = focusRevision
        draw()
    }

    private fun point(pin: LocalMapPin): Feature =
        Feature.fromGeometry(Point.fromLngLat(pin.point.longitude, pin.point.latitude)).apply {
            addStringProperty("localId", pin.id)
        }

    private fun draw() {
        if (!foreground || destroyed || !styleReady) return
        val available = map ?: return
        val style = available.style ?: return
        try {
            if (latestPins != drawnPins || latestSelected != drawnSelected) {
                val circles = latestPins.mapNotNull { pin ->
                    val ring = MapGeometry.accuracyCircle(pin.point, pin.radiusMetres)
                    if (ring.isEmpty()) null else Feature.fromGeometry(
                        Polygon.fromLngLats(listOf(ring.map { Point.fromLngLat(it.longitude, it.latitude) })))
                }
                style.getSourceAs<GeoJsonSource>(ACCURACY_SOURCE)
                    ?.setGeoJson(FeatureCollection.fromFeatures(circles))
                style.getSourceAs<GeoJsonSource>(MARKER_SOURCE)
                    ?.setGeoJson(FeatureCollection.fromFeatures(latestPins.map(::point)))
                style.getSourceAs<GeoJsonSource>(SELECTED_SOURCE)
                    ?.setGeoJson(FeatureCollection.fromFeatures(latestPins.filter { it.id == latestSelected }.map(::point)))
                drawnPins = latestPins
                drawnSelected = latestSelected
            }
            // Camera follows explicit selection, never recentres on every refresh or render.
            if (appliedFocus != latestFocus && latestPins.isNotEmpty()) {
                val selectedPin = if (latestFocus == 0) null else latestPins.firstOrNull { it.id == latestSelected }
                val targets = if (selectedPin != null) listOf(selectedPin) else latestPins
                val distinct = targets.map { it.point }.distinct()
                if (distinct.size <= 1 || distinct.maxOf { it.longitude } - distinct.minOf { it.longitude } > 180.0) {
                    val target = selectedPin ?: targets.first()
                    available.moveCamera(CameraUpdateFactory.newLatLngZoom(
                        LatLng(target.point.latitude, target.point.longitude), MapGeometry.zoomForAccuracy(target.radiusMetres)))
                } else {
                    val bounds = LatLngBounds.Builder().apply {
                        distinct.forEach { include(LatLng(it.latitude, it.longitude)) }
                    }.build()
                    available.moveCamera(CameraUpdateFactory.newLatLngBounds(bounds,
                        (48 * view.resources.displayMetrics.density).toInt()))
                }
                appliedFocus = latestFocus
            }
        } catch (_: Exception) { EmbeddedBasemapPolicy.stage(BasemapStage.STYLE_FAILED); render(MapRenderState.UNAVAILABLE) }
    }

    fun destroy() {
        if (destroyed) return
        if (foreground) setForeground(false)
        destroyed = true
        view.onDestroy()
    }
}
