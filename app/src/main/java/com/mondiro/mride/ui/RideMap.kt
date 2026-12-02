package com.mondiro.mride.ui

import android.content.res.Resources
import android.graphics.PointF
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.border
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.mondiro.mride.data.Prefs
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.gestures.MoveGestureDetector
import org.maplibre.android.gestures.RotateGestureDetector
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonOptions
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import kotlin.math.roundToInt

/** Góc xoay hiện tại của bản đồ (cập nhật liên tục, không gây vẽ lại giao diện). */
class MapCam { var bearing: Double = 0.0 }

/** Toạ độ đơn giản dùng chung trong app. */
data class GeoPoint(val latitude: Double, val longitude: Double)

/** Bản đồ vector OpenFreeMap (dữ liệu OpenStreetMap), miễn phí, không cần khoá. */
object MapStyles {
    const val DARK = "https://tiles.openfreemap.org/styles/dark"
    const val COLOR = "https://tiles.openfreemap.org/styles/liberty"
    const val FALLBACK = "https://tiles.openfreemap.org/styles/bright"
}

private val density get() = Resources.getSystem().displayMetrics.density
private const val RED = "#E5383B"
private const val FADED = "#6A3538"

/** Bảng màu theo tốc độ (km/h): chậm = đỏ → nhanh = xanh dương. Dùng chung cho đường đi và thanh chú thích. */
val SPEED_STOPS = listOf(
    0f to "#E5383B", 10f to "#F28C28", 20f to "#F5C842",
    30f to "#2EB872", 45f to "#1FB5C9", 60f to "#3D7BFF",
)

private fun speedColorExpr(): Expression = Expression.interpolate(
    Expression.linear(), Expression.get("s"),
    *SPEED_STOPS.map { (v, c) -> Expression.stop(v, Expression.color(android.graphics.Color.parseColor(c))) }.toTypedArray(),
)

/** Máy bay dùng thang 0–900 km/h: nhân hệ số này để dùng chung bảng màu 0–60 của đi xe. */
const val FLIGHT_SCALE = 60f / 900f

/**
 * Đường bay 3D: mỗi đoạn là một dải hẹp (~250 m) treo ở đúng độ cao thật → nhìn nghiêng thành vòng cung
 * (cất cánh → bay bằng → hạ cánh). Kèm "màn chiếu" mờ từ mặt đất lên tới dải bay.
 */
private fun flightRibbon(pts: List<GeoPoint>, alts: List<Float>, colorS: List<Float>): FeatureCollection {
    val feats = ArrayList<Feature>()
    if (pts.size < 2) return FeatureCollection.fromFeatures(feats)
    val step = maxOf(1, pts.size / 1200)
    val idx = (pts.indices step step).toMutableList().also { if (it.last() != pts.size - 1) it.add(pts.size - 1) }
    val hw = 450.0   // dải rộng ~900 m
    val k = 4f       // phóng đại độ cao ×4 để thấy rõ vòng cung
    for (k in 0 until idx.size - 1) {
        val i = idx[k]; val j = idx[k + 1]
        val a = pts[i]; val b = pts[j]
        val cos = Math.cos(Math.toRadians(a.latitude))
        val dy = (b.latitude - a.latitude) * 111320.0
        val dx = (b.longitude - a.longitude) * 111320.0 * cos
        val len = Math.hypot(dx, dy)
        if (len < 1.0) continue
        val oLat = (dx / len) * hw / 111320.0
        val oLon = (-dy / len) * hw / (111320.0 * cos)
        val ring = listOf(
            Point.fromLngLat(a.longitude + oLon, a.latitude + oLat), Point.fromLngLat(b.longitude + oLon, b.latitude + oLat),
            Point.fromLngLat(b.longitude - oLon, b.latitude - oLat), Point.fromLngLat(a.longitude - oLon, a.latitude - oLat),
            Point.fromLngLat(a.longitude + oLon, a.latitude + oLat),
        )
        val top = maxOf(alts.getOrElse(i) { 0f }, alts.getOrElse(j) { 0f }).coerceAtLeast(0f) * k + 150f
        feats.add(Feature.fromGeometry(org.maplibre.geojson.Polygon.fromLngLats(listOf(ring))).also {
            it.addNumberProperty("h", top)
            it.addNumberProperty("b", (top - 420f).coerceAtLeast(0f))
            it.addNumberProperty("s", colorS.getOrElse(i) { 0f })
        })
    }
    return FeatureCollection.fromFeatures(feats)
}

/** Khối máy bay đỏ lơ lửng ở độ cao (đã phóng đại ×4) tại vị trí hiện tại. */
private fun planeBox(p: GeoPoint, alt: Float): FeatureCollection {
    val hw = 700.0
    val cos = Math.cos(Math.toRadians(p.latitude))
    val dLat = hw / 111320.0
    val dLon = hw / (111320.0 * cos)
    val top = alt.coerceAtLeast(0f) * 4f + 450f
    val ring = listOf(
        Point.fromLngLat(p.longitude - dLon, p.latitude - dLat), Point.fromLngLat(p.longitude + dLon, p.latitude - dLat),
        Point.fromLngLat(p.longitude + dLon, p.latitude + dLat), Point.fromLngLat(p.longitude - dLon, p.latitude + dLat),
        Point.fromLngLat(p.longitude - dLon, p.latitude - dLat),
    )
    return FeatureCollection.fromFeatures(listOf(Feature.fromGeometry(org.maplibre.geojson.Polygon.fromLngLats(listOf(ring))).also {
        it.addNumberProperty("h", top); it.addNumberProperty("b", (top - 900f).coerceAtLeast(0f))
    }))
}

/** Làm mượt tốc độ GPS (trung bình trượt) để màu đổi từ từ, không lốm đốm. */
fun smoothSpeeds(v: List<Float>, w: Int = 3): List<Float> = v.indices.map { i ->
    var sum = 0f
    var n = 0
    for (k in maxOf(0, i - w)..minOf(v.size - 1, i + w)) { sum += v[k]; n++ }
    if (n == 0) 0f else sum / n
}

/**
 * Đường tô màu theo tốc độ: gộp các điểm liền nhau có tốc độ gần nhau (bước 3 km/h) thành một nét dài.
 * Nét dài không bị bản đồ lược bỏ khi zoom xa (trước đây mỗi đoạn nối 2 điểm GPS quá ngắn nên bị mất).
 */
private fun speedSegments(tracks: List<List<GeoPoint>>, speeds: List<List<Float>>): FeatureCollection {
    val feats = ArrayList<Feature>()
    tracks.forEachIndexed { k, t ->
        val sp = speeds.getOrNull(k) ?: return@forEachIndexed
        if (t.size < 2) return@forEachIndexed
        fun bucket(i: Int) = (((sp.getOrElse(i) { 0f } + sp.getOrElse(i + 1) { 0f }) / 2f) / 3f).roundToInt()
        var run = arrayListOf(t[0], t[1])
        var b = bucket(0)
        for (i in 1 until t.size - 1) {
            val nb = bucket(i)
            if (nb != b) {
                feats.add(Feature.fromGeometry(lineOf(run)).also { it.addNumberProperty("s", b * 3f) })
                run = arrayListOf(t[i])
                b = nb
            }
            run.add(t[i + 1])
        }
        feats.add(Feature.fromGeometry(lineOf(run)).also { it.addNumberProperty("s", b * 3f) })
    }
    return FeatureCollection.fromFeatures(feats)
}

private fun emptyFc(): FeatureCollection = FeatureCollection.fromFeatures(ArrayList<Feature>())

private fun lineOf(pts: List<GeoPoint>) =
    LineString.fromLngLats(pts.map { Point.fromLngLat(it.longitude, it.latitude) })

private fun pointFc(p: GeoPoint?, label: String? = null): FeatureCollection =
    if (p == null) emptyFc()
    else FeatureCollection.fromFeatures(listOf(Feature.fromGeometry(Point.fromLngLat(p.longitude, p.latitude)).also {
        if (label != null) it.addStringProperty("label", label)
    }))

private fun addRideLayers(s: Style) {
    // tolerance 0: không lược bớt điểm của đường đi khi zoom xa
    val keep = GeoJsonOptions().withTolerance(0f)
    for (id in listOf("tracks", "progress", "flight3d")) s.addSource(GeoJsonSource(id, emptyFc(), keep))
    s.addSource(GeoJsonSource("plane3d", emptyFc()))
    for (id in listOf("start", "dot")) s.addSource(GeoJsonSource(id, emptyFc()))
    s.addLayer(
        LineLayer("tracks-glow", "tracks").withProperties(
            PropertyFactory.lineColor(RED), PropertyFactory.lineWidth(11f), PropertyFactory.lineOpacity(0.22f),
            PropertyFactory.lineCap(Property.LINE_CAP_ROUND), PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
        )
    )
    s.addLayer(
        LineLayer("tracks-line", "tracks").withProperties(
            PropertyFactory.lineColor(RED), PropertyFactory.lineWidth(4.5f),
            PropertyFactory.lineCap(Property.LINE_CAP_ROUND), PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
        )
    )
    s.addLayer(
        LineLayer("progress-line", "progress").withProperties(
            PropertyFactory.lineColor(RED), PropertyFactory.lineWidth(4.5f),
            PropertyFactory.lineCap(Property.LINE_CAP_ROUND), PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
        )
    )
    s.addLayer(
        org.maplibre.android.style.layers.FillExtrusionLayer("flight-curtain", "flight3d").withProperties(
            PropertyFactory.fillExtrusionColor("#FFFFFF"), PropertyFactory.fillExtrusionOpacity(0.22f),
            PropertyFactory.fillExtrusionBase(0f), PropertyFactory.fillExtrusionHeight(Expression.get("h")),
        )
    )
    s.addLayer(
        org.maplibre.android.style.layers.FillExtrusionLayer("flight-ribbon", "flight3d").withProperties(
            PropertyFactory.fillExtrusionColor(speedColorExpr()), PropertyFactory.fillExtrusionOpacity(0.95f),
            PropertyFactory.fillExtrusionBase(Expression.get("b")), PropertyFactory.fillExtrusionHeight(Expression.get("h")),
        )
    )
    s.addLayer(
        org.maplibre.android.style.layers.FillExtrusionLayer("plane", "plane3d").withProperties(
            PropertyFactory.fillExtrusionColor("#E5383B"), PropertyFactory.fillExtrusionOpacity(1f),
            PropertyFactory.fillExtrusionBase(Expression.get("b")), PropertyFactory.fillExtrusionHeight(Expression.get("h")),
        )
    )
    s.addLayer(
        CircleLayer("start-c", "start").withProperties(
            PropertyFactory.circleRadius(5.5f), PropertyFactory.circleColor("#1F2126"),
            PropertyFactory.circleStrokeColor("#E8E9EC"), PropertyFactory.circleStrokeWidth(3f),
        )
    )
    s.addLayer(
        CircleLayer("dot-halo", "dot").withProperties(
            PropertyFactory.circleRadius(15f), PropertyFactory.circleColor(RED), PropertyFactory.circleOpacity(0.25f),
        )
    )
    s.addLayer(
        CircleLayer("dot-c", "dot").withProperties(
            PropertyFactory.circleRadius(7f), PropertyFactory.circleColor(RED),
            PropertyFactory.circleStrokeColor("#FFFFFF"), PropertyFactory.circleStrokeWidth(3f),
        )
    )
    s.addLayer(
        SymbolLayer("dot-label", "dot").withProperties(
            PropertyFactory.textField(Expression.get("label")),
            PropertyFactory.textFont(arrayOf("Noto Sans Bold")),
            PropertyFactory.textSize(12.5f),
            PropertyFactory.textColor("#FFFFFF"),
            PropertyFactory.textHaloColor("#1F2126"),
            PropertyFactory.textHaloWidth(2.4f),
            PropertyFactory.textOffset(arrayOf(0f, -2.0f)),
            PropertyFactory.textAllowOverlap(true),
            PropertyFactory.textIgnorePlacement(true),
        )
    )
}

/** Tên địa điểm ưu tiên tiếng Việt (tên gốc OSM ở VN đã là tiếng Việt có dấu). */
private fun vietnameseLabels(s: Style) {
    val nameLayers = setOf(
        "place", "transportation_name", "water_name", "poi", "aerodrome_label",
        "mountain_peak", "park", "waterway", "aeroway",
    )
    val viName = Expression.coalesce(
        Expression.get("name:vi"), Expression.get("name"), Expression.get("name:latin"), Expression.get("name_en"),
    )
    for (l in s.layers) {
        if (l !is SymbolLayer) continue
        val id = l.id
        if (id.contains("shield") || id.contains("housenumber") || id.contains("ref")) continue
        if (l.sourceLayer !in nameLayers) continue
        try {
            l.setProperties(PropertyFactory.textField(viName))
        } catch (_: Exception) {
        }
    }
}

/** Kiểu tối gốc gần như đơn sắc: tô màu sông, cây xanh, đường lớn để nhìn xa vẫn phân biệt được. */
private fun tintDark(s: Style) {
    for (l in s.layers) {
        val id = l.id
        try {
            when (l) {
                is FillLayer -> when (l.sourceLayer) {
                    "water" -> l.setProperties(PropertyFactory.fillColor("#1E4A63"))
                    "park" -> l.setProperties(PropertyFactory.fillColor("#1E3B2A"))
                    "landcover" -> l.setProperties(PropertyFactory.fillColor("#1D3527"))
                    "building" -> l.setProperties(PropertyFactory.fillColor("#2E3138"))
                }
                is LineLayer -> when {
                    l.sourceLayer == "waterway" -> l.setProperties(PropertyFactory.lineColor("#1E4A63"))
                    l.sourceLayer == "transportation" && !id.contains("casing") && !id.contains("rail") -> when {
                        id.contains("motorway") || id.contains("trunk") ->
                            l.setProperties(PropertyFactory.lineColor("#C27B32"))
                        id.contains("primary") ->
                            l.setProperties(PropertyFactory.lineColor("#9C7A45"))
                        id.contains("secondary") || id.contains("tertiary") ->
                            l.setProperties(PropertyFactory.lineColor("#6E6A5E"))
                    }
                }
                is SymbolLayer -> if (l.sourceLayer == "water_name") {
                    l.setProperties(PropertyFactory.textColor("#7FB3D1"))
                }
            }
        } catch (_: Exception) {
        }
    }
}

/** Thêm lớp nhà khối 3D (ẩn sẵn), đặt dưới đường đi. Dùng nguồn dữ liệu "building" của kiểu bản đồ. */
private fun setup3d(s: Style) {
    if (s.getLayer("mride-3d") != null) return
    val src = s.layers.firstOrNull { (it as? FillLayer)?.sourceLayer == "building" }?.let { (it as FillLayer).sourceId }
        ?: s.sources.firstOrNull { it is org.maplibre.android.style.sources.VectorSource }?.id ?: return
    val layer = org.maplibre.android.style.layers.FillExtrusionLayer("mride-3d", src).apply {
        sourceLayer = "building"
        minZoom = 14f
        setProperties(
            PropertyFactory.fillExtrusionColor("#D9D3C8"),
            PropertyFactory.fillExtrusionHeight(Expression.coalesce(Expression.get("render_height"), Expression.literal(8))),
            PropertyFactory.fillExtrusionBase(Expression.coalesce(Expression.get("render_min_height"), Expression.literal(0))),
            PropertyFactory.fillExtrusionOpacity(0.85f),
            PropertyFactory.visibility(Property.NONE),
        )
    }
    try { s.addLayerBelow(layer, "tracks-glow") } catch (e: Exception) { s.addLayer(layer) }
}

/**
 * @param bottomPadFrac phần chiều cao bản đồ bị bảng phía dưới che, để căn đường đi vào phần còn thấy.
 */
@Composable
fun RideMap(
    modifier: Modifier,
    tracks: List<List<GeoPoint>>,
    faded: Boolean = false,
    progress: List<GeoPoint>? = null,
    dot: GeoPoint? = null,
    fitKey: Any? = null,
    fallbackCenter: GeoPoint? = null,
    bottomPadFrac: Double = 0.0,
    follow: Boolean = false,
    bearing: Double? = null,
    onUserGesture: (() -> Unit)? = null,
    dotLabel: String? = null,
    onRouteTap: ((Int) -> Unit)? = null,
    onUserRotate: (() -> Unit)? = null,
    cam: MapCam? = null,
    northTick: Int = 0,
    onMapTap: (() -> Unit)? = null,
    speeds: List<List<Float>>? = null,
    progressGrey: Boolean = false,
    followSmooth: Boolean = false,
    mode3d: Boolean = false,
    altitudes: List<Float>? = null,
    followZoom: Double = 16.5,
    planeAlt: Float? = null,
) {
    val ctx = LocalContext.current
    val gestureCb by rememberUpdatedState(onUserGesture)
    val tapCb by rememberUpdatedState(onRouteTap)
    val rotateCb by rememberUpdatedState(onUserRotate)
    val camRef by rememberUpdatedState(cam)
    val tracksRef by rememberUpdatedState(tracks)
    val mapTapCb by rememberUpdatedState(onMapTap)
    var followAnimUntil by remember { mutableLongStateOf(0L) }
    val dark by Prefs.mapDark.collectAsState()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val mapView = remember {
        MapLibre.getInstance(ctx)
        val opts = MapLibreMapOptions.createFromAttributes(ctx)
            .foregroundLoadColor(0xFF1F2126.toInt())
            .textureMode(true)
        MapView(ctx, opts).apply { onCreate(null) }
    }
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    var style by remember { mutableStateOf<Style?>(null) }

    DisposableEffect(lifecycle) {
        var started = false
        var resumed = false
        fun sync(state: Lifecycle.State) {
            val wantStart = state.isAtLeast(Lifecycle.State.STARTED)
            val wantResume = state.isAtLeast(Lifecycle.State.RESUMED)
            if (wantStart && !started) { mapView.onStart(); started = true }
            if (wantResume && !resumed) { mapView.onResume(); resumed = true }
            if (!wantResume && resumed) { mapView.onPause(); resumed = false }
            if (!wantStart && started) { mapView.onStop(); started = false }
        }
        val obs = LifecycleEventObserver { _, _ -> sync(lifecycle.currentState) }
        lifecycle.addObserver(obs)
        sync(lifecycle.currentState)
        onDispose {
            lifecycle.removeObserver(obs)
            sync(Lifecycle.State.CREATED)
            mapView.onDestroy()
        }
    }

    LaunchedEffect(Unit) {
        mapView.getMapAsync { m ->
            m.uiSettings.isCompassEnabled = false
            m.uiSettings.isRotateGesturesEnabled = false
            m.uiSettings.isTiltGesturesEnabled = false
            m.uiSettings.isLogoEnabled = false
            m.uiSettings.isAttributionEnabled = false
            m.setMaxZoomPreference(19.0)
            m.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(10.7769, 106.7009), 13.0))
            // Chỉ kéo bằng 1 ngón mới tắt bám xe; zoom 2 ngón vẫn giữ bám xe
            m.addOnMoveListener(object : MapLibreMap.OnMoveListener {
                override fun onMoveBegin(detector: MoveGestureDetector) {
                    if (detector.pointersCount <= 1) gestureCb?.invoke()
                }
                override fun onMove(detector: MoveGestureDetector) {}
                override fun onMoveEnd(detector: MoveGestureDetector) {}
            })
            // Xoay tự do bằng 2 ngón → tắt chế độ xoay theo xe
            m.addOnRotateListener(object : MapLibreMap.OnRotateListener {
                override fun onRotateBegin(detector: RotateGestureDetector) { rotateCb?.invoke() }
                override fun onRotate(detector: RotateGestureDetector) {}
                override fun onRotateEnd(detector: RotateGestureDetector) {}
            })
            m.addOnCameraMoveListener { camRef?.bearing = m.cameraPosition.bearing }
            // Chạm vào đường đi → báo vị trí điểm gần nhất để tua tới đó
            m.addOnMapClickListener { ll ->
                val cb = tapCb
                val pts = tracksRef.firstOrNull()
                if (cb != null && pts != null) {
                    val tap = m.projection.toScreenLocation(ll)
                    var best = -1
                    var bd = Float.MAX_VALUE
                    pts.forEachIndexed { k, g ->
                        val q = m.projection.toScreenLocation(LatLng(g.latitude, g.longitude))
                        val dd = (q.x - tap.x) * (q.x - tap.x) + (q.y - tap.y) * (q.y - tap.y)
                        if (dd < bd) { bd = dd; best = k }
                    }
                    val lim = 30 * density
                    if (best >= 0 && bd < lim * lim) { cb(best); return@addOnMapClickListener true }
                }
                mapTapCb?.invoke()
                false
            }
            map = m
        }
    }

    LaunchedEffect(map, dark) {
        val m = map ?: return@LaunchedEffect
        style = null
        var triedFallback = false
        val onLoaded = Style.OnStyleLoaded { s ->
            vietnameseLabels(s)
            if (dark) tintDark(s)
            addRideLayers(s)
            setup3d(s)
            style = s
        }
        mapView.addOnDidFailLoadingMapListener {
            if (!triedFallback) {
                triedFallback = true
                m.setStyle(Style.Builder().fromUri(MapStyles.FALLBACK), onLoaded)
            }
        }
        m.setStyle(Style.Builder().fromUri(if (dark) MapStyles.DARK else MapStyles.COLOR), onLoaded)
    }

    LaunchedEffect(style, tracks, faded, speeds) {
        val s = style ?: return@LaunchedEffect
        val line = s.getLayerAs<LineLayer>("tracks-line")
        val glow = s.getLayerAs<LineLayer>("tracks-glow")
        if (speeds != null) {
            // Tô màu theo tốc độ; viền tối mờ phía dưới để nổi trên nền bản đồ màu
            s.getSourceAs<GeoJsonSource>("tracks")?.setGeoJson(speedSegments(tracks, speeds))
            line?.setProperties(PropertyFactory.lineColor(speedColorExpr()), PropertyFactory.lineWidth(5f))
            glow?.setProperties(
                PropertyFactory.visibility(Property.VISIBLE), PropertyFactory.lineColor("#2A2C31"),
                PropertyFactory.lineOpacity(1f), PropertyFactory.lineWidth(7.5f),
            )
        } else {
            val feats = tracks.filter { it.size >= 2 }.map { Feature.fromGeometry(lineOf(it)) }
            s.getSourceAs<GeoJsonSource>("tracks")?.setGeoJson(FeatureCollection.fromFeatures(feats))
            line?.setProperties(PropertyFactory.lineColor(if (faded) FADED else RED), PropertyFactory.lineWidth(4.5f))
            glow?.setProperties(
                PropertyFactory.visibility(if (faded) Property.NONE else Property.VISIBLE),
                PropertyFactory.lineColor(RED), PropertyFactory.lineOpacity(0.22f), PropertyFactory.lineWidth(11f),
            )
        }
        s.getSourceAs<GeoJsonSource>("start")?.setGeoJson(pointFc(tracks.firstOrNull()?.firstOrNull()))
    }

    // Phát lại: đoạn chưa đi phủ màu xám lên trên đường màu
    LaunchedEffect(style, progressGrey) {
        val s = style ?: return@LaunchedEffect
        s.getLayerAs<LineLayer>("progress-line")?.setProperties(
            PropertyFactory.lineColor(if (progressGrey) "#A3A8B0" else RED),
            PropertyFactory.lineWidth(if (progressGrey) 5.5f else 4.5f),
            PropertyFactory.lineOpacity(if (progressGrey) 0.92f else 1f),
        )
    }

    SideEffect {
        val s = style ?: return@SideEffect
        val p = progress
        s.getSourceAs<GeoJsonSource>("progress")?.setGeoJson(
            if (p != null && p.size >= 2) FeatureCollection.fromFeatures(listOf(Feature.fromGeometry(lineOf(p))))
            else emptyFc()
        )
        s.getSourceAs<GeoJsonSource>("dot")?.setGeoJson(pointFc(dot, dotLabel))
        s.getSourceAs<GeoJsonSource>("plane3d")?.setGeoJson(
            if (mode3d && planeAlt != null && dot != null) planeBox(dot, planeAlt) else emptyFc()
        )
        // Bám theo xe: camera chạy theo chấm đỏ mỗi khung hình
        val m = map
        if (follow && m != null && dot != null && System.currentTimeMillis() > followAnimUntil) {
            val target = LatLng(dot.latitude, dot.longitude)
            if (bearing != null) {
                // Xoay bản đồ theo hướng xe: đầu xe luôn hướng lên trên
                m.moveCamera(
                    CameraUpdateFactory.newCameraPosition(
                        CameraPosition.Builder(m.cameraPosition).target(target).bearing(bearing).build()
                    )
                )
            } else {
                if (followSmooth) m.animateCamera(CameraUpdateFactory.newLatLng(target), 900)
                else m.moveCamera(CameraUpdateFactory.newLatLng(target))
            }
        }
    }

    // Xoay 2 ngón chỉ bật ở màn phát lại
    LaunchedEffect(map, onUserRotate != null) {
        map?.uiSettings?.isRotateGesturesEnabled = onUserRotate != null
    }

    // Về hướng Bắc khi không bám xe (khi bám xe thì màn phát lại tự xoay dần qua tham số bearing)
    LaunchedEffect(map, northTick) {
        val m = map ?: return@LaunchedEffect
        if (northTick > 0 && !follow) m.animateCamera(CameraUpdateFactory.bearingTo(0.0), 400)
    }

    // Đường bay 3D (chỉ khi bật 3D và có độ cao)
    LaunchedEffect(style, tracks, speeds, altitudes, mode3d) {
        val s = style ?: return@LaunchedEffect
        val pts = tracks.firstOrNull()
        val fcx = if (mode3d && altitudes != null && pts != null && pts.size >= 2)
            flightRibbon(pts, altitudes, speeds?.firstOrNull() ?: emptyList()) else emptyFc()
        s.getSourceAs<GeoJsonSource>("flight3d")?.setGeoJson(fcx)
    }

    // Chế độ 3D: nghiêng bản đồ kiểu dẫn đường + nhà khối 3D; tắt thì về phẳng cho nhẹ
    LaunchedEffect(map, style, mode3d) {
        val m = map ?: return@LaunchedEffect
        val s = style ?: return@LaunchedEffect
        s.getLayer("mride-3d")?.setProperties(PropertyFactory.visibility(if (mode3d) Property.VISIBLE else Property.NONE))
        m.uiSettings.isTiltGesturesEnabled = mode3d
        m.setMaxPitchPreference(if (mode3d) 65.0 else 0.0)
        val cur = m.cameraPosition
        if ((cur.tilt > 1.0) == mode3d) return@LaunchedEffect   // đã đúng trạng thái, không làm gián đoạn camera
        val target = CameraPosition.Builder(cur).tilt(if (mode3d) 58.0 else 0.0)
            .zoom(if (mode3d && follow) maxOf(cur.zoom, followZoom + 0.3) else cur.zoom).build()
        m.animateCamera(CameraUpdateFactory.newCameraPosition(target), 700)
    }

    // Bật bám xe: chừa chỗ cho bảng điều khiển phía dưới rồi phóng to mượt vào xe
    LaunchedEffect(map, follow, dot != null, bottomPadFrac) {
        val m = map ?: return@LaunchedEffect
        if (follow) {
            val d = dot ?: return@LaunchedEffect
            val h = mapView.height.toDouble()
            val top = 80.0 * density
            val bottom = h * bottomPadFrac + 24.0 * density
            m.moveCamera(CameraUpdateFactory.paddingTo(0.0, top, 0.0, bottom))
            // zoom bằng 2 ngón sẽ phóng to quanh xe
            m.uiSettings.focalPoint = PointF(mapView.width / 2f, (top + (h - top - bottom) / 2).toFloat())
            followAnimUntil = System.currentTimeMillis() + 800
            val z = m.cameraPosition.zoom.let { if (it < followZoom - 2.5 || it > followZoom + 4) followZoom else it }
            m.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(d.latitude, d.longitude), z), 750)
        } else {
            // tắt bám xe: giữ nguyên khung nhìn hiện tại, không lùi ra cả tuyến
            m.uiSettings.focalPoint = null
        }
    }

    LaunchedEffect(map, fitKey, fallbackCenter != null) {
        val m = map ?: return@LaunchedEffect
        if (follow) return@LaunchedEffect
        val all = tracks.flatten()
        mapView.post {
            val h = mapView.height
            val side = (36 * density).toInt()
            val top = (80 * density).toInt()
            val bottom = (h * bottomPadFrac).toInt() + (24 * density).toInt()
            try {
                if (all.size >= 2) {
                    val b = LatLngBounds.Builder()
                    all.forEach { b.include(LatLng(it.latitude, it.longitude)) }
                    m.moveCamera(CameraUpdateFactory.newLatLngBounds(b.build(), side, top, side, bottom))
                    if (m.cameraPosition.zoom > 17) m.moveCamera(CameraUpdateFactory.zoomTo(17.0))
                } else if (all.size == 1) {
                    m.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(all[0].latitude, all[0].longitude), 16.0))
                } else if (fallbackCenter != null) {
                    m.moveCamera(
                        CameraUpdateFactory.newLatLngZoom(LatLng(fallbackCenter.latitude, fallbackCenter.longitude), 15.0)
                    )
                }
            } catch (_: Exception) {
                // các điểm trùng nhau → không tạo được khung, giữ camera hiện tại
                all.firstOrNull()?.let {
                    m.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(it.latitude, it.longitude), 16.0))
                }
            }
        }
    }

    Box(modifier) {
        AndroidView(factory = { mapView }, modifier = Modifier.fillMaxSize())
        Text(
            "© OpenFreeMap © OpenStreetMap",
            fontSize = 9.sp, color = C.muted,
            modifier = Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(end = 12.dp, top = 46.dp),
        )
    }
}


/** Thanh chú thích màu theo tốc độ. */
@Composable
fun SpeedLegend(modifier: Modifier = Modifier, flight: Boolean = false) {
    val maxV = SPEED_STOPS.last().first
    val stops = SPEED_STOPS.map { (v, c) -> v / maxV to androidx.compose.ui.graphics.Color(android.graphics.Color.parseColor(c)) }
    androidx.compose.foundation.layout.Column(
        modifier
            .background(C.chrome.copy(alpha = .88f), androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 7.dp)
            .width(196.dp),
    ) {
        Text(if (flight) "Tốc độ bay (km/h)" else "Tốc độ (km/h)", fontSize = 10.sp, color = C.muted)
        Box(
            Modifier.padding(top = 4.dp).fillMaxWidth().height(7.dp)
                .clip(androidx.compose.foundation.shape.RoundedCornerShape(4.dp))
                .background(androidx.compose.ui.graphics.Brush.horizontalGradient(*stops.toTypedArray()))
        )
        Box(Modifier.fillMaxWidth().padding(top = 3.dp)) {
            SPEED_STOPS.forEach { (v, _) ->
                Text(
                    (if (flight) (v * 15).toInt() else v.toInt()).let { if (v == maxV) "$it+" else "$it" },
                    fontSize = 10.sp, color = C.text, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                    modifier = Modifier.align(androidx.compose.ui.BiasAlignment(v / maxV * 2f - 1f, 0f)),
                )
            }
        }
    }
}


/** Màu theo tốc độ, nội suy theo cùng thang màu với đường đi. */
fun speedColor(kmh: Float): androidx.compose.ui.graphics.Color {
    val stops = SPEED_STOPS
    if (kmh <= stops.first().first) return androidx.compose.ui.graphics.Color(android.graphics.Color.parseColor(stops.first().second))
    for (i in 0 until stops.size - 1) {
        val (v0, c0) = stops[i]
        val (v1, c1) = stops[i + 1]
        if (kmh <= v1) {
            val f = (kmh - v0) / (v1 - v0)
            return androidx.compose.ui.graphics.lerp(
                androidx.compose.ui.graphics.Color(android.graphics.Color.parseColor(c0)),
                androidx.compose.ui.graphics.Color(android.graphics.Color.parseColor(c1)), f,
            )
        }
    }
    return androidx.compose.ui.graphics.Color(android.graphics.Color.parseColor(stops.last().second))
}

/** Đồng hồ tốc độ tròn khi đang ghi: số km/h to, viền đổi màu theo tốc độ. */
@Composable
fun SpeedBubble(kmh: Float, modifier: Modifier = Modifier) {
    val ring by androidx.compose.animation.animateColorAsState(speedColor(kmh), label = "ring")
    Box(
        modifier.size(88.dp)
            .background(C.chrome.copy(alpha = .92f), androidx.compose.foundation.shape.CircleShape)
            .border(4.dp, ring, androidx.compose.foundation.shape.CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.foundation.layout.Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                "${kmh.toInt()}", fontSize = 30.sp, color = C.text,
                fontWeight = androidx.compose.ui.text.font.FontWeight.ExtraBold,
            )
            Text("km/h", fontSize = 10.sp, color = C.muted)
        }
    }
}


/** Đồng hồ tốc độ hình vòng cung, gắn ngay trên bảng "Hôm nay" (chỉ hiện khi đang ghi). */
@Composable
fun SpeedGauge(kmh: Float, modifier: Modifier = Modifier) {
    val col by androidx.compose.animation.animateColorAsState(speedColor(kmh), label = "gc")
    val frac by androidx.compose.animation.core.animateFloatAsState((kmh / 80f).coerceIn(0f, 1f), label = "gf")
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(topStart = 80.dp, topEnd = 80.dp)
    Box(
        modifier.width(156.dp).height(88.dp).background(C.panel.copy(alpha = .97f), shape),
        contentAlignment = Alignment.BottomCenter,
    ) {
        androidx.compose.foundation.Canvas(
            Modifier.matchParentSize().padding(start = 14.dp, end = 14.dp, top = 12.dp)
        ) {
            val sw = 9.dp.toPx()
            val d = size.width - sw
            val tl = androidx.compose.ui.geometry.Offset(sw / 2, sw / 2)
            val sz = androidx.compose.ui.geometry.Size(d, d)
            val st = androidx.compose.ui.graphics.drawscope.Stroke(sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
            drawArc(C.track, 180f, 180f, false, tl, sz, style = st)
            if (frac > 0.005f) drawArc(col, 180f, 180f * frac, false, tl, sz, style = st)
        }
        androidx.compose.foundation.layout.Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(bottom = 4.dp),
        ) {
            Text(
                "${kmh.toInt()}", fontSize = 30.sp, color = C.text,
                fontWeight = androidx.compose.ui.text.font.FontWeight.ExtraBold,
            )
            Text("km/h", fontSize = 10.sp, color = C.muted)
        }
    }
}
