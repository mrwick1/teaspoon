package dev.mrwick.magnifier

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.MeteringRectangle
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Size
import android.view.Surface

private const val MOST_DOTS = 8_000_000 // 16 MB in memory. More does not show more on these zoom steps.

/**
 * The camera on the back of the phone. It works on its own thread, because Android can take long to open and close a
 * camera. Call it from the main thread. It calls [onProblem] there if the camera stops or does not start.
 */
class LiveCamera(context: Context, private val onProblem: () -> Unit) {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val id = manager.cameraIdList.first { manager.getCameraCharacteristics(it)[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_BACK }
    private val facts = manager.getCameraCharacteristics(id)
    private val whole = Rect(facts[CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE]!!).apply { offsetTo(0, 0) }

    /** The live picture and the photo have the same shape, so the picture does not jump when you freeze it. */
    val size: Size
    private val photoSize: Size

    /** How far the camera is turned from the top of the phone, in degrees. */
    val turned = facts[CameraCharacteristics.SENSOR_ORIENTATION]!!
    val hasLight = facts[CameraCharacteristics.FLASH_INFO_AVAILABLE] == true
    val mostZoom = facts[CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM] ?: 1f
    private val focusModes = facts[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES]!!
    val canFocus = CaptureRequest.CONTROL_AF_MODE_AUTO in focusModes

    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("camera").apply { start() }
    private val work = Handler(thread.looper)

    // Only the camera thread uses these.
    private var turn = 0 // Goes up with each open and close, so a late answer of Android does not count.
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var screen: Surface? = null
    private var reader: ImageReader? = null
    private var onPhoto: ((Bitmap?) -> Unit)? = null
    private var zoom = 1f
    private var light = false
    private var focusing = false

    init {
        val sizes = facts[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]!!
        val display = context.resources.displayMetrics
        val long = maxOf(display.widthPixels, display.heightPixels)
        val short = minOf(display.widthPixels, display.heightPixels, 1080) // Android promises no more than this next to a photo.
        val live = sizes.getOutputSizes(SurfaceTexture::class.java)
        size = live.filter { it.width <= long && it.height <= short }.maxByOrNull { dots(it) } ?: live.minBy { dots(it) }
        val photos = sizes.getOutputSizes(ImageFormat.JPEG).toList()
        val same = photos.filter { Math.abs(it.width * size.height - it.height * size.width) <= it.width * size.height / 50 }.ifEmpty { photos }
        photoSize = same.filter { dots(it) <= MOST_DOTS }.maxByOrNull { dots(it) } ?: same.minBy { dots(it) }
    }

    private fun dots(size: Size) = size.width * size.height

    /** Android can throw at each call if the camera just went away. */
    private fun safely(action: () -> Unit) = try {
        action()
    } catch (e: Exception) {
        fail()
    }

    private fun fail() {
        shut()
        main.post(onProblem)
    }

    /** Shows the camera on [texture]. The app must have the permission. */
    @SuppressLint("MissingPermission")
    fun open(texture: SurfaceTexture, zoom: Float, light: Boolean) = work.post {
        shut()
        val mine = turn
        this.zoom = zoom
        this.light = light
        safely {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (turn != mine) return camera.close()
                    device = camera
                    safely { start(camera, texture, mine) }
                }

                override fun onDisconnected(camera: CameraDevice) = lost(camera)
                override fun onError(camera: CameraDevice, error: Int) = lost(camera)

                private fun lost(camera: CameraDevice) {
                    camera.close()
                    if (turn == mine) fail()
                }
            }, work)
        }
    }

    @Suppress("DEPRECATION") // The new way needs Android 9.
    private fun start(camera: CameraDevice, texture: SurfaceTexture, mine: Int) {
        texture.setDefaultBufferSize(size.width, size.height)
        val screen = Surface(texture).also { screen = it }
        val reader = ImageReader.newInstance(photoSize.width, photoSize.height, ImageFormat.JPEG, 1).also { reader = it }
        reader.setOnImageAvailableListener({ from ->
            val bytes = from.acquireNextImage()?.use { image -> image.planes[0].buffer.let { ByteArray(it.remaining()).also(it::get) } }
            answer(bytes?.let(::read))
        }, work)
        camera.createCaptureSession(listOf(screen, reader.surface), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(new: CameraCaptureSession) {
                if (turn != mine) return
                session = new
                safely(::show)
            }

            override fun onConfigureFailed(new: CameraCaptureSession) {
                if (turn == mine) fail()
            }
        }, work)
    }

    private fun read(bytes: ByteArray) = try {
        val options = BitmapFactory.Options()
        options.inPreferredConfig = Bitmap.Config.RGB_565 // Half the memory.
        while (photoSize.width / options.inSampleSize.coerceAtLeast(1) * (photoSize.height / options.inSampleSize.coerceAtLeast(1)) > MOST_DOTS) options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    } catch (e: OutOfMemoryError) {
        null
    }

    private fun request(kind: Int, to: Surface, part: Rect) = device!!.createCaptureRequest(kind).apply {
        addTarget(to)
        this[CaptureRequest.SCALER_CROP_REGION] = part
        if (hasLight) this[CaptureRequest.FLASH_MODE] = if (light) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
        val always = CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        if (focusing || always !in focusModes && canFocus) this[CaptureRequest.CONTROL_AF_MODE] = CaptureRequest.CONTROL_AF_MODE_AUTO
        else if (always in focusModes) this[CaptureRequest.CONTROL_AF_MODE] = always
    }

    /** The middle of the sensor, which is what you see. */
    private fun part(share: Float) = Rect(whole).apply { inset((whole.width() * (1 - share) / 2).toInt(), (whole.height() * (1 - share) / 2).toInt()) }

    private fun live() = request(CameraDevice.TEMPLATE_PREVIEW, screen!!, part(1 / zoom.coerceAtMost(mostZoom)))

    private fun show() {
        session?.setRepeatingRequest(live().build(), null, work)
    }

    fun zoom(to: Float) = work.post {
        zoom = to
        safely(::show)
    }

    fun light(on: Boolean) = work.post {
        light = on
        safely(::show)
    }

    private val stopFocusing = Runnable {
        focusing = false
        safely(::show)
    }

    /** Focuses once on the middle. The camera does it by itself too, but it can choose the wrong thing. */
    fun focus() = work.post {
        val session = session ?: return@post
        if (!canFocus) return@post
        focusing = true
        safely {
            val request = live()
            if ((facts[CameraCharacteristics.CONTROL_MAX_REGIONS_AF] ?: 0) > 0) {
                request[CaptureRequest.CONTROL_AF_REGIONS] = arrayOf(MeteringRectangle(part(0.2f / zoom.coerceAtMost(mostZoom)), MeteringRectangle.METERING_WEIGHT_MAX))
            }
            session.setRepeatingRequest(request.build(), null, work)
            request[CaptureRequest.CONTROL_AF_TRIGGER] = CaptureRequest.CONTROL_AF_TRIGGER_START
            session.capture(request.build(), null, work)
        }
        work.removeCallbacks(stopFocusing)
        work.postDelayed(stopFocusing, 5000)
    }

    /** Takes a photo of all that the camera sees, and gives it to [then], or null if it fails. The photo is not turned. */
    fun photo(then: (Bitmap?) -> Unit) = work.post {
        val session = session
        if (session == null || onPhoto != null) return@post Unit.also { main.post { then(null) } }
        onPhoto = then
        work.postDelayed(tooLate, 5000)
        safely {
            val request = request(CameraDevice.TEMPLATE_STILL_CAPTURE, reader!!.surface, whole)
            request[CaptureRequest.JPEG_ORIENTATION] = 0
            request[CaptureRequest.JPEG_QUALITY] = 95
            session.capture(request.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) = answer(null)
            }, work)
        }
    }

    private val tooLate = Runnable { answer(null) }

    private fun answer(photo: Bitmap?) {
        work.removeCallbacks(tooLate)
        val then = onPhoto ?: return
        onPhoto = null
        main.post { then(photo) }
    }

    /** Stops the camera and its light. [then] runs on the camera thread. */
    fun close(then: () -> Unit = {}) = work.post {
        shut()
        then()
    }

    private fun shut() {
        turn++
        answer(null)
        work.removeCallbacks(stopFocusing)
        focusing = false
        device?.close() // This also closes the session.
        reader?.close()
        screen?.release()
        device = null
        session = null
        reader = null
        screen = null
    }

    /** Ends the thread, after the work that waits. */
    fun end() = thread.quitSafely()
}
