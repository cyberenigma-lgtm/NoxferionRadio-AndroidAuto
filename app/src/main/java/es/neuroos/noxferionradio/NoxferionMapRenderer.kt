package es.neuroos.noxferionradio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.util.LruCache
import android.view.Surface
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.tan

/**
 * Renderizador nativo de mapa oscuro (CartoDB Dark Matter / OpenStreetMap)
 * directamente sobre el Surface de Android Auto.
 * - 0 € / sin API key de Google.
 * - Cache acotada en RAM (48 tiles) + disco (cacheDir/nox_tiles).
 * - Sin fugas: Executor limitado a 2 hilos y liberado en release().
 */
class NoxferionMapRenderer(context: Context) {

    enum class MapMode(val label: String) {
        NIGHT("NOCHE"),
        DAY("DÍA"),
        SATELLITE("SATÉLITE")
    }

    companion object {
        private const val TILE_SIZE = 256
        private const val MAX_RAM_TILES = 64
        private const val MAX_ZOOM = 18
        private const val MIN_ZOOM = 4
        private const val DEFAULT_LAT = 42.8125 // Pamplona por defecto hasta recibir GPS
        private const val DEFAULT_LON = -1.6458
    }

    private val diskDir = File(context.cacheDir, "nox_tiles_v2").apply { mkdirs() }
    private val memCache = LruCache<String, Bitmap>(MAX_RAM_TILES)
    private val inFlight = Collections.synchronizedSet(mutableSetOf<String>())
    private val executor = Executors.newFixedThreadPool(2)
    private val released = AtomicBoolean(false)

    @Volatile private var surface: Surface? = null
    @Volatile private var surfaceW: Int = 0
    @Volatile private var surfaceH: Int = 0
    @Volatile private var visibleArea: Rect? = null

    @Volatile private var lat: Double = DEFAULT_LAT
    @Volatile private var lon: Double = DEFAULT_LON
    @Volatile private var zoom: Int = 15
    @Volatile private var bearingDeg: Float = 0f
    @Volatile private var speedKmh: Int = 0
    @Volatile private var hasGpsFix: Boolean = false
    @Volatile private var isRadioPlaying: Boolean = false
    @Volatile private var nowPlaying: String = "Noxferion Radio · En directo"
    @Volatile private var mapMode: MapMode = MapMode.NIGHT

    private val bgPaint = Paint().apply { color = Color.rgb(6, 12, 24) }
    private val gridPaint = Paint().apply {
        color = Color.argb(35, 0, 200, 255)
        strokeWidth = 1f
        style = Paint.Style.STROKE
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(70, 0, 200, 255)
        style = Paint.Style.FILL
    }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0, 210, 255)
        style = Paint.Style.FILL
    }
    private val markerStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeWidth = 3f
        style = Paint.Style.STROKE
    }
    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 8, 18, 36)
        style = Paint.Style.FILL
    }
    private val pillBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(140, 56, 189, 248)
        strokeWidth = 2f
        style = Paint.Style.STROKE
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 26f
        isFakeBoldText = true
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(148, 210, 255)
        textSize = 20f
    }
    private val speedNumPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 44f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }
    private val speedUnitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(125, 211, 252)
        textSize = 16f
        textAlign = Paint.Align.CENTER
    }
    private val tileRectDst = Rect()
    private val arrowPath = Path()
    // Filtro nocturno azul noche/negro (corrige el tinte morado sobre OSM 100% gratis)
    private val darkTilePaint = Paint().apply {
        val matrix = ColorMatrix(
            floatArrayOf(
                -0.68f, -0.10f, -0.10f, 0f, 202f,
                -0.10f, -0.62f, -0.08f, 0f, 205f,
                -0.06f, -0.06f, -0.52f, 0f, 196f,
                 0f,     0f,     0f,    1f,   0f
            )
        )
        colorFilter = ColorMatrixColorFilter(matrix)
    }
    private val satTilePaint = Paint().apply {
        isFilterBitmap = true
    }

    fun setSurface(s: Surface?, width: Int, height: Int) {
        surface = s
        surfaceW = width
        surfaceH = height
        renderFrame()
    }

    fun setVisibleArea(area: Rect?) {
        visibleArea = area
        renderFrame()
    }

    fun updateLocation(newLat: Double, newLon: Double, newBearing: Float, newSpeedMs: Float) {
        lat = newLat
        lon = newLon
        if (newBearing != 0f) bearingDeg = newBearing
        speedKmh = if (newSpeedMs > 0f) (newSpeedMs * 3.6f).toInt() else 0
        hasGpsFix = true
        renderFrame()
    }

    fun updateRadioState(playing: Boolean, title: String?) {
        isRadioPlaying = playing
        if (!title.isNullOrBlank()) nowPlaying = title
        renderFrame()
    }

    fun zoomIn() {
        if (zoom < MAX_ZOOM) {
            zoom++
            renderFrame()
        }
    }

    fun zoomOut() {
        if (zoom > MIN_ZOOM) {
            zoom--
            renderFrame()
        }
    }

    fun recenter() {
        renderFrame()
    }

    fun cycleMapMode(): MapMode {
        val values = MapMode.values()
        mapMode = values[(mapMode.ordinal + 1) % values.size]
        renderFrame()
        return mapMode
    }

    fun currentMapMode(): MapMode = mapMode

    @Synchronized
    fun renderFrame() {
        if (released.get()) return
        val s = surface ?: return
        if (!s.isValid || surfaceW <= 0 || surfaceH <= 0) return

        var canvas: Canvas? = null
        try {
            canvas = s.lockCanvas(null) ?: return
            canvas.drawRect(0f, 0f, surfaceW.toFloat(), surfaceH.toFloat(), bgPaint)

            val cx = surfaceW / 2f
            val cy = surfaceH / 2f
            val n = 1 shl zoom
            val worldPxX = ((lon + 180.0) / 360.0) * n * TILE_SIZE
            val latRad = lat * PI / 180.0
            val worldPxY = (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0 * n * TILE_SIZE

            val centerTileX = floor(worldPxX / TILE_SIZE).toInt()
            val centerTileY = floor(worldPxY / TILE_SIZE).toInt()
            val tilesX = (surfaceW / TILE_SIZE) / 2 + 2
            val tilesY = (surfaceH / TILE_SIZE) / 2 + 2

            for (dy in -tilesY..tilesY) {
                val ty = centerTileY + dy
                if (ty < 0 || ty >= n) continue
                for (dx in -tilesX..tilesX) {
                    val tx = ((centerTileX + dx) % n + n) % n
                    val drawX = (cx + (centerTileX + dx) * TILE_SIZE - worldPxX).toInt()
                    val drawY = (cy + ty * TILE_SIZE - worldPxY).toInt()
                    if (drawX + TILE_SIZE < 0 || drawX > surfaceW || drawY + TILE_SIZE < 0 || drawY > surfaceH) {
                        continue
                    }
                    tileRectDst.set(drawX, drawY, drawX + TILE_SIZE, drawY + TILE_SIZE)
                    val bmp = getTileBitmap(zoom, tx, ty, mapMode)
                    if (bmp != null && !bmp.isRecycled) {
                        val p = when (mapMode) {
                            MapMode.NIGHT -> darkTilePaint
                            MapMode.DAY -> null
                            MapMode.SATELLITE -> satTilePaint
                        }
                        canvas.drawBitmap(bmp, null, tileRectDst, p)
                    } else {
                        canvas.drawRect(tileRectDst, gridPaint)
                    }
                }
            }

            // Marcador GPS cyan brillante + flecha de rumbo
            canvas.drawCircle(cx, cy, if (hasGpsFix) 36f else 28f, glowPaint)
            canvas.save()
            canvas.rotate(bearingDeg, cx, cy)
            arrowPath.reset()
            arrowPath.moveTo(cx, cy - 22f)
            arrowPath.lineTo(cx + 15f, cy + 16f)
            arrowPath.lineTo(cx, cy + 8f)
            arrowPath.lineTo(cx - 15f, cy + 16f)
            arrowPath.close()
            canvas.drawPath(arrowPath, markerPaint)
            canvas.drawPath(arrowPath, markerStroke)
            canvas.restore()

            // Area visible segura (respetando margenes de Android Auto)
            val left = (visibleArea?.left ?: 24) + 18f
            val bottom = (visibleArea?.bottom ?: surfaceH - 24) - 18f

            // Tarjeta de velocidad (esquina inferior izquierda)
            val spdRect = RectF(left, bottom - 92f, left + 112f, bottom)
            canvas.drawRoundRect(spdRect, 20f, 20f, pillBgPaint)
            canvas.drawRoundRect(spdRect, 20f, 20f, pillBorderPaint)
            canvas.drawText("$speedKmh", spdRect.centerX(), spdRect.top + 52f, speedNumPaint)
            canvas.drawText("km/h", spdRect.centerX(), spdRect.top + 76f, speedUnitPaint)

            // Tarjeta de radio en directo (titulo completo hasta 2 lineas + modo de mapa)
            val radioLeft = spdRect.right + 14f
            val maxRadioRight = (visibleArea?.right ?: surfaceW - 24) - 18f
            val radioRight = (radioLeft + 520f).coerceAtMost(maxRadioRight)
            if (radioRight - radioLeft > 160f) {
                val lines = wrapText(nowPlaying, radioRectWidth(radioRight - radioLeft), titlePaint, 2)
                val boxH = if (lines.size > 1) 114f else 92f
                val radioRect = RectF(radioLeft, bottom - boxH, radioRight, bottom)
                canvas.drawRoundRect(radioRect, 20f, 20f, pillBgPaint)
                canvas.drawRoundRect(radioRect, 20f, 20f, pillBorderPaint)
                val statusLabel = if (isRadioPlaying) "● EN DIRECTO" else "❚❚ PAUSA"
                val gpsLabel = if (hasGpsFix) "GPS OK" else "GPS…"
                canvas.drawText(
                    "$statusLabel  ·  $gpsLabel  ·  ${mapMode.label}  ·  z$zoom",
                    radioRect.left + 20f,
                    radioRect.top + 32f,
                    subPaint
                )
                lines.forEachIndexed { idx, line ->
                    canvas.drawText(line, radioRect.left + 20f, radioRect.top + 64f + idx * 30f, titlePaint)
                }
            }
        } catch (_: Exception) {
            // Superficie liberada durante el dibujado: ignorar de forma segura
        } finally {
            try {
                if (canvas != null) s.unlockCanvasAndPost(canvas)
            } catch (_: Exception) {}
        }
    }

    private fun clipText(text: String, maxWidth: Float, paint: Paint): String {
        if (paint.measureText(text) <= maxWidth) return text
        var end = text.length
        while (end > 3 && paint.measureText(text, 0, end) + paint.measureText("…") > maxWidth) {
            end--
        }
        return text.substring(0, end) + "…"
    }

    private fun radioRectWidth(totalWidth: Float): Float = (totalWidth - 40f).coerceAtLeast(80f)

    private fun wrapText(text: String, maxWidth: Float, paint: Paint, maxLines: Int): List<String> {
        if (paint.measureText(text) <= maxWidth) return listOf(text)
        val words = text.split(" ")
        val lines = mutableListOf<String>()
        var current = ""
        for (w in words) {
            val candidate = if (current.isEmpty()) w else "$current $w"
            if (paint.measureText(candidate) <= maxWidth) {
                current = candidate
            } else {
                if (current.isNotEmpty()) lines.add(current)
                current = w
                if (lines.size == maxLines - 1) break
            }
        }
        val remaining = if (lines.size == maxLines - 1) {
            val consumed = lines.sumOf { it.split(" ").size }
            words.drop(consumed).joinToString(" ")
        } else {
            current
        }
        if (remaining.isNotEmpty()) {
            lines.add(clipText(remaining, maxWidth, paint))
        }
        return lines.take(maxLines)
    }

    private fun getTileBitmap(z: Int, x: Int, y: Int, mode: MapMode): Bitmap? {
        val isSat = (mode == MapMode.SATELLITE)
        val prefix = if (isSat) "sat" else "osm"
        val key = "${prefix}_${z}_${x}_${y}"
        memCache.get(key)?.let { return it }

        val diskFile = File(diskDir, "$key.png")
        if (diskFile.exists() && diskFile.length() > 100L) {
            val bmp = try { BitmapFactory.decodeFile(diskFile.absolutePath) } catch (_: Exception) { null }
            if (bmp != null) {
                memCache.put(key, bmp)
                return bmp
            }
        }

        if (!released.get() && inFlight.add(key)) {
            executor.execute {
                var conn: HttpURLConnection? = null
                try {
                    val tileUrl = if (isSat) {
                        "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/$z/$y/$x"
                    } else {
                        "https://tile.openstreetmap.org/$z/$x/$y.png"
                    }
                    val url = URL(tileUrl)
                    conn = (url.openConnection() as HttpURLConnection).apply {
                        connectTimeout = 6000
                        readTimeout = 6000
                        setRequestProperty("User-Agent", "NoxferionRadio/2.1.0 (https://radio.neuro-os.es)")
                    }
                    if (conn.responseCode == 200) {
                        val bytes = conn.inputStream.use { it.readBytes() }
                        if (bytes.size > 100) {
                            FileOutputStream(diskFile).use { it.write(bytes) }
                            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            if (bmp != null && !released.get()) {
                                memCache.put(key, bmp)
                                renderFrame()
                            }
                        }
                    }
                } catch (_: Exception) {
                    // Sin cobertura momentanea: se reintenta al mover/hacer zoom
                } finally {
                    try { conn?.disconnect() } catch (_: Exception) {}
                    inFlight.remove(key)
                }
            }
        }
        return null
    }

    fun release() {
        if (released.compareAndSet(false, true)) {
            surface = null
            executor.shutdownNow()
            inFlight.clear()
            memCache.evictAll()
        }
    }
}
