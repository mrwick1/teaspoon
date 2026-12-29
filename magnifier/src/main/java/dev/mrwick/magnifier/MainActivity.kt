package dev.mrwick.magnifier

import android.Manifest.permission.CAMERA
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.content.res.Configuration
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Toast
import dev.mrwick.ui.R as Ui
import dev.mrwick.ui.StartScreen
import dev.mrwick.ui.askPrivacy
import dev.mrwick.ui.placeParts
import dev.mrwick.ui.setScreen
import java.text.NumberFormat
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

private const val MOST_ZOOM = 10f

/** The live picture of the camera, larger. It opens at once, and asks for the camera only the first time. */
class MainActivity : Activity(), TextureView.SurfaceTextureListener, DisplayManager.DisplayListener {
    private val settings by lazy { getSharedPreferences("settings", Context.MODE_PRIVATE) }
    private var camera: LiveCamera? = null
    private lateinit var live: TextureView
    private lateinit var picture: PictureView
    private var zoom = 2f
    private var colors = Colors.NORMAL
    private var light = false
    private var freezing = false
    private var resumed = false
    private var asked = false // Android asks for the permission now.
    private val allowed get() = checkSelfPermission(CAMERA) == PERMISSION_GRANTED

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        zoom = settings.getFloat("zoom", zoom).coerceIn(1f, MOST_ZOOM)
        colors = Colors.values().getOrElse(settings.getInt("colors", 0)) { colors }
        getSystemService(DisplayManager::class.java).registerDisplayListener(this, null)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (!allowed) return showStart()
        if (camera == null) showCamera() else start()
    }

    override fun onPause() {
        resumed = false
        camera?.close()
        settings.edit().putFloat("zoom", zoom).putInt("colors", colors.ordinal).apply()
        super.onPause()
    }

    override fun onDestroy() {
        getSystemService(DisplayManager::class.java).unregisterDisplayListener(this)
        camera?.close()
        camera?.end()
        super.onDestroy()
    }

    // Without the camera

    /** Says why the app needs the camera. After you refuse twice, Android does not ask any more, so the button opens the settings. */
    private fun showStart() {
        val refused = settings.getBoolean("refused", false) && !shouldShowRequestPermissionRationale(CAMERA)
        val start = StartScreen(this, R.string.title, R.string.title, R.string.why, if (refused) R.string.open_settings else R.string.use_camera)
        start.show(emptyList())
        if (refused) start.showMessage(R.string.refused)
        start.button.setOnClickListener {
            if (refused) startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            else if (!asked) {
                asked = true
                requestPermissions(arrayOf(CAMERA), 0)
            }
        }
        setScreen(start)
    }

    override fun onRequestPermissionsResult(request: Int, names: Array<String>, results: IntArray) {
        asked = false
        if (results.isNotEmpty()) settings.edit().putBoolean("refused", !allowed).apply() // It is empty if you closed the question.
        if (!allowed && resumed) showStart()
    }

    private fun showProblem() {
        camera?.close()
        camera?.end()
        camera = null
        freezing = false
        val start = StartScreen(this, R.string.title, R.string.title, R.string.why, R.string.try_again)
        start.show(emptyList())
        start.showMessage(R.string.cannot_start)
        start.button.setOnClickListener { showCamera() }
        setScreen(start)
    }

    // With the camera

    private fun showCamera() {
        val camera = try {
            LiveCamera(this) { if (resumed) showProblem() }.also { camera = it }
        } catch (e: Exception) { // No camera on the back, or Android does not answer.
            return showProblem()
        }
        setScreen(layoutInflater.inflate(R.layout.main, null))
        placeParts(resources.configuration)
        live = findViewById(R.id.live)
        live.surfaceTextureListener = this
        picture = findViewById(R.id.picture)
        picture.onTap = { if (picture.photo == null) camera.focus() }
        picture.isClickable = camera.canFocus
        picture.onZoom = { zoomTo(zoom * it) }
        picture.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> place() }
        findViewById<View>(R.id.privacy).setOnClickListener { askPrivacy { tell(it) } }
        findViewById<View>(R.id.closer).setOnClickListener { zoomTo(zoom * 1.25f) }
        findViewById<View>(R.id.farther).setOnClickListener { zoomTo(zoom / 1.25f) }
        findViewById<SeekBar>(R.id.zoom).setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, at: Int, byYou: Boolean) {
                if (byYou) zoomTo(MOST_ZOOM.pow(at / 100f)) // Each step feels the same.
            }

            override fun onStartTrackingTouch(bar: SeekBar) = Unit
            override fun onStopTrackingTouch(bar: SeekBar) = Unit
        })
        addColors()
        findViewById<View>(R.id.light).run {
            visibility = if (camera.hasLight) View.VISIBLE else View.GONE
            setOnClickListener {
                light = !light
                camera.light(light)
                refresh()
            }
        }
        findViewById<View>(R.id.freeze).setOnClickListener { if (picture.photo == null) freeze() else unfreeze() }
        zoomTo(zoom)
        color(colors)
        refresh()
    }

    private fun tell(text: Int) = Toast.makeText(applicationContext, text, Toast.LENGTH_LONG).show()

    /** Opens the camera, if there is a place to show it. */
    private fun start() {
        val texture = live.surfaceTexture
        if (resumed && allowed && picture.photo == null && texture != null) camera?.open(texture, zoom, light)
        place()
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) = start()
    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = place()
    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        val camera = camera ?: return true
        camera.close { texture.release() } // Not before the camera stops.
        return false
    }

    override fun onConfigurationChanged(new: Configuration) {
        super.onConfigurationChanged(new)
        placeParts(new)
    }

    // Turning the phone upside down changes nothing else.
    override fun onDisplayChanged(display: Int) = place()
    override fun onDisplayAdded(display: Int) = Unit
    override fun onDisplayRemoved(display: Int) = Unit

    /** Android stretches the camera over the view and does not turn it with the screen. This puts it right, and fills the view. */
    private fun place() {
        val camera = camera ?: return
        val turns = live.display?.rotation ?: return
        val width = live.width.toFloat()
        val height = live.height.toFloat()
        if (width == 0f || height == 0f) return
        val sideways = camera.turned % 180 != 0
        val wide = (if (sideways) camera.size.height else camera.size.width).toFloat()
        val high = (if (sideways) camera.size.width else camera.size.height).toFloat()
        val fill = if (turns % 2 == 0) maxOf(width / wide, height / high) else maxOf(width / high, height / wide)
        val scale = fill * (zoom / camera.mostZoom).coerceAtLeast(1f) // The camera itself may not zoom so far.
        val matrix = Matrix()
        matrix.setScale(wide / width * scale, high / height * scale, width / 2, height / 2)
        matrix.postRotate(-90f * turns, width / 2, height / 2)
        live.setTransform(matrix)
        live.invalidate()
    }

    private fun zoomTo(to: Float) {
        zoom = to.coerceIn(1f, MOST_ZOOM)
        picture.zoom = zoom
        if (picture.photo == null) camera?.zoom(zoom)
        place()
        findViewById<SeekBar>(R.id.zoom).run {
            progress = (100 * ln(zoom) / ln(MOST_ZOOM)).roundToInt()
            if (Build.VERSION.SDK_INT >= 30) stateDescription = getString(R.string.zoom_times, NumberFormat.getInstance().also { it.maximumFractionDigits = 1 }.format(zoom))
        }
    }

    // Colors

    /** Each button shows its colors itself. The chosen one has a thick line around it. */
    private fun addColors() {
        val row = findViewById<LinearLayout>(R.id.colors)
        val dp = resources.displayMetrics.density
        for (each in Colors.values()) {
            val normal = each == Colors.NORMAL
            fun shape(line: Float, color: Int) = GradientDrawable().apply {
                setColor(if (normal) getColor(Ui.color.background) else each.paper)
                cornerRadius = 100 * dp
                setStroke((line * dp).toInt(), getColor(color))
            }
            row.addView((layoutInflater.inflate(R.layout.color, row, false) as Button).apply {
                background = StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_selected), shape(4f, R.color.brand_text))
                    addState(intArrayOf(), shape(1f, Ui.color.steel))
                }
                setTextColor(if (normal) getColor(Ui.color.text) else each.ink)
                contentDescription = getString(each.label)
                tag = each
                setOnClickListener { color(each) }
            })
        }
    }

    private fun color(to: Colors) {
        colors = to
        live.setLayerPaint(to.paint)
        picture.paint = to.paint
        val row = findViewById<LinearLayout>(R.id.colors)
        for (i in 0 until row.childCount) row.getChildAt(i).run { isSelected = tag == to }
    }

    // Freeze

    private fun freeze() {
        if (freezing) return
        freezing = true
        refresh()
        val camera = camera!!
        val degrees = (camera.turned - 90 * live.display.rotation + 360) % 360
        camera.photo { photo ->
            if (isDestroyed || this.camera != camera) return@photo
            freezing = false
            if (photo != null) {
                picture.freeze(photo, degrees)
                light = false
                camera.close() // The camera and its light need a lot of power.
            } else if (resumed) tell(R.string.cannot_freeze)
            refresh()
        }
    }

    private fun unfreeze() {
        picture.freeze(null)
        refresh()
        start()
    }

    private fun refresh() {
        val frozen = picture.photo != null
        findViewById<Button>(R.id.freeze).run {
            setText(if (freezing) R.string.freezing else if (frozen) R.string.unfreeze else R.string.freeze)
            setCompoundDrawablesRelativeWithIntrinsicBounds(0, if (frozen) R.drawable.unfreeze else R.drawable.freeze, 0, 0)
            isEnabled = !freezing
        }
        findViewById<View>(R.id.light).run {
            isSelected = light
            isEnabled = !frozen && !freezing
            alpha = if (isEnabled) 1f else 0.4f
        }
        picture.contentDescription = getString(if (frozen) R.string.frozen else R.string.camera)
    }

    /** Back goes from the frozen picture to the live one. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (camera != null && picture.photo != null) unfreeze() else @Suppress("DEPRECATION") super.onBackPressed()
    }

    // The volume buttons zoom, because they are easier to feel than the small buttons.

    override fun onKeyDown(code: Int, event: KeyEvent): Boolean {
        if (!zoomsWithVolume(code)) return super.onKeyDown(code, event)
        zoomTo(if (code == KeyEvent.KEYCODE_VOLUME_UP) zoom * 1.25f else zoom / 1.25f) // Holding the button repeats this.
        return true
    }

    override fun onKeyUp(code: Int, event: KeyEvent): Boolean = if (zoomsWithVolume(code)) true else super.onKeyUp(code, event)

    /** A screen reader uses these buttons for its voice, so they keep their job then. */
    private fun zoomsWithVolume(code: Int) = camera != null &&
        (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) &&
        !getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled
}
