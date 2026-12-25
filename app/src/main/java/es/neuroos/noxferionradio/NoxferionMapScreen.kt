package es.neuroos.noxferionradio

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors

/**
 * Pantalla principal nativa en Android Auto (v2.0):
 * - Renderiza el mapa oscuro OpenStreetMap con GPS y velocidad en el Surface.
 * - Conecta con NoxferionMediaService para Play/Pausa y titulo en directo.
 */
class NoxferionMapScreen(carContext: CarContext) : Screen(carContext), SurfaceCallback, DefaultLifecycleObserver {

    private val renderer = NoxferionMapRenderer(carContext)
    private var locationManager: LocationManager? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null
    private var radioPlaying: Boolean = false

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            renderer.updateLocation(
                location.latitude,
                location.longitude,
                location.bearing,
                location.speed
            )
        }
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            radioPlaying = isPlaying
            renderer.updateRadioState(isPlaying, null)
            invalidate()
        }
        override fun onPlaylistMetadataChanged(mediaMetadata: MediaMetadata) {
            renderer.updateRadioState(radioPlaying, mediaMetadata.title?.toString())
        }
        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
            renderer.updateRadioState(radioPlaying, mediaMetadata.title?.toString())
        }
    }

    init {
        lifecycle.addObserver(this)
    }

    override fun onStart(owner: LifecycleOwner) {
        carContext.getCarService(AppManager::class.java).setSurfaceCallback(this)
        startLocationUpdates()
        connectMediaController()
    }

    override fun onStop(owner: LifecycleOwner) {
        stopLocationUpdates()
        disconnectMediaController()
        try {
            carContext.getCarService(AppManager::class.java).setSurfaceCallback(null)
        } catch (_: Exception) {}
    }

    override fun onDestroy(owner: LifecycleOwner) {
        stopLocationUpdates()
        disconnectMediaController()
        renderer.release()
    }

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        renderer.setSurface(
            surfaceContainer.surface,
            surfaceContainer.width,
            surfaceContainer.height
        )
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        renderer.setVisibleArea(visibleArea)
    }

    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
        renderer.setSurface(null, 0, 0)
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        val hasFine = ContextCompat.checkSelfPermission(carContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(carContext, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return

        val lm = carContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        locationManager = lm
        try {
            val last = (if (hasFine) lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) else null)
                ?: lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            if (last != null) {
                renderer.updateLocation(last.latitude, last.longitude, last.bearing, last.speed)
            }
            if (hasFine && lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1500L, 2f, locationListener, Looper.getMainLooper())
            }
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 4000L, 10f, locationListener, Looper.getMainLooper())
            }
        } catch (_: Exception) {}
    }

    private fun stopLocationUpdates() {
        try {
            locationManager?.removeUpdates(locationListener)
        } catch (_: Exception) {}
        locationManager = null
    }

    private fun connectMediaController() {
        if (controllerFuture != null) return
        val token = SessionToken(carContext, ComponentName(carContext, NoxferionMediaService::class.java))
        val future = MediaController.Builder(carContext, token).buildAsync()
        controllerFuture = future
        future.addListener({
            try {
                val ctrl = future.get()
                mediaController = ctrl
                radioPlaying = ctrl.isPlaying
                ctrl.addListener(playerListener)
                val title = ctrl.playlistMetadata.title?.toString()
                    ?: ctrl.mediaMetadata.title?.toString()
                renderer.updateRadioState(radioPlaying, title)
                invalidate()
            } catch (_: Exception) {}
        }, MoreExecutors.directExecutor())
    }

    private fun disconnectMediaController() {
        try {
            mediaController?.removeListener(playerListener)
        } catch (_: Exception) {}
        mediaController = null
        controllerFuture?.let {
            try { MediaController.releaseFuture(it) } catch (_: Exception) {}
        }
        controllerFuture = null
    }

    private fun toggleRadio() {
        val ctrl = mediaController ?: run {
            connectMediaController()
            return
        }
        if (ctrl.isPlaying) {
            ctrl.pause()
        } else {
            ctrl.prepare()
            ctrl.play()
        }
    }

    override fun onGetTemplate(): Template {
        val layersIcon = CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ic_layers)).build()
        val zoomInIcon = CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ic_zoom_in)).build()
        val zoomOutIcon = CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ic_zoom_out)).build()
        val gpsIcon = CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ic_gps)).build()

        // Regla estricta de Jetpack Car App Library (NavigationTemplate):
        // ActionStrip permite como maximo 1 accion con texto; las demas solo icono.
        val actionStrip = ActionStrip.Builder()
            .addAction(
                Action.Builder()
                    .setTitle(if (radioPlaying) "Pausa" else "Radio")
                    .setOnClickListener { toggleRadio() }
                    .build()
            )
            .addAction(
                Action.Builder()
                    .setIcon(layersIcon)
                    .setOnClickListener { renderer.cycleMapMode() }
                    .build()
            )
            .addAction(
                Action.Builder()
                    .setIcon(zoomInIcon)
                    .setOnClickListener { renderer.zoomIn() }
                    .build()
            )
            .addAction(
                Action.Builder()
                    .setIcon(zoomOutIcon)
                    .setOnClickListener { renderer.zoomOut() }
                    .build()
            )
            .build()

        val builder = NavigationTemplate.Builder()
            .setActionStrip(actionStrip)

        if (carContext.carAppApiLevel >= 2) {
            val mapStrip = ActionStrip.Builder()
                .addAction(
                    Action.Builder()
                        .setIcon(gpsIcon)
                        .setOnClickListener { renderer.recenter() }
                        .build()
                )
                .build()
            builder.setMapActionStrip(mapStrip)
        }

        return builder.build()
    }
}

