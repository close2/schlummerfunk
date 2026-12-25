package monster.hexe.schlummerfunk.connection

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.util.Range
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import java.util.concurrent.Executor
import kotlin.math.abs
import monster.hexe.schlummerfunk.monitor.Diag
import org.webrtc.EglBase
import org.webrtc.SurfaceTextureHelper
import org.webrtc.TextureBufferImpl
import org.webrtc.VideoFrame
import org.webrtc.VideoSource

data class CameraConfig(val front: Boolean, val torch: Boolean, val boost: Boolean)

/** Feeds a [VideoSource]. Unlike WebRTC's own capturer it can use the torch and long exposures. */
class Camera(context: Context, egl: EglBase.Context, private val source: VideoSource, private val onFailed: () -> Unit) {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val helper = SurfaceTextureHelper.create("camera", egl)
    private val handler = helper.handler
    private val executor = Executor { handler.post(it) }

    // Everything below is used on the camera thread only.
    private var config: CameraConfig? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var surface: Surface? = null
    private var generation = 0
    private var sensorOrientation = 0
    private var facingFront = false
    @Volatile private var deviceOrientation = 0

    private val orientation = object : OrientationEventListener(context) {
        override fun onOrientationChanged(degrees: Int) {
            if (degrees == ORIENTATION_UNKNOWN) return // flat
            val nearest = (degrees + 45) / 90 * 90 % 360
            val distance = abs(degrees - deviceOrientation).let { minOf(it, 360 - it) }
            if (nearest != deviceOrientation && distance > 55) deviceOrientation = nearest
        }
    }

    /** Null switches the camera off. */
    fun set(new: CameraConfig?) {
        handler.post {
            val old = config
            if (new == old) return@post
            config = new
            if (new == null) stop()
            else if (old == null || old.front != new.front || session == null) start(new)
            else session?.let { request(it, new) }
        }
    }

    fun dispose() {
        handler.post { config = null; stop() }
        helper.dispose()
    }

    private fun stop() {
        generation++
        orientation.disable()
        helper.stopListening()
        session = null
        device?.close()
        device = null
        surface?.release()
        surface = null
        source.capturerObserver.onCapturerStopped()
    }

    private fun failed(what: String) {
        Diag.log("camera: $what")
        stop()
        config = null
        onFailed()
    }

    /** Sensors are 4:3. A wider picture only loses its upper and lower edge, where the child's head or feet may be.
     *  But if the camera offers only tiny pictures in 4:3, a wide one is better. */
    private fun distance(s: Size) = abs(s.width - WIDTH) + abs(s.height - HEIGHT) + if (abs(s.width * 3 - s.height * 4) > s.height / 10) 300 else 0

    @SuppressLint("MissingPermission")
    private fun start(cfg: CameraConfig) {
        stop()
        val run = generation
        try {
            val wanted = if (cfg.front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            val ids = manager.cameraIdList
            val id = ids.firstOrNull { manager.getCameraCharacteristics(it)[CameraCharacteristics.LENS_FACING] == wanted }
                ?: ids.firstOrNull() ?: return failed("none")
            val info = manager.getCameraCharacteristics(id)
            sensorOrientation = info[CameraCharacteristics.SENSOR_ORIENTATION] ?: 0
            facingFront = info[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_FRONT
            val size = info[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]?.getOutputSizes(SurfaceTexture::class.java)
                ?.minByOrNull(::distance) ?: return failed("no size")
            manager.openCamera(id, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (run != generation) return camera.close()
                    device = camera
                    helper.setTextureSize(size.width, size.height)
                    val target = Surface(helper.surfaceTexture)
                    surface = target
                    camera.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                        listOf(OutputConfiguration(target)), executor, object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                if (run != generation) return
                                session = s
                                source.capturerObserver.onCapturerStarted(true)
                                orientation.enable()
                                helper.startListening(::onFrame)
                                request(s, config ?: cfg)
                            }

                            override fun onConfigureFailed(s: CameraCaptureSession) {
                                if (run == generation) failed("configuration")
                            }
                        }))
                }

                override fun onDisconnected(camera: CameraDevice) {
                    if (run == generation) failed("taken by another app") else camera.close()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    if (run == generation) failed("error $error") else camera.close()
                }
            })
        } catch (e: CameraAccessException) {
            failed("access ${e.reason}")
        } catch (e: SecurityException) {
            failed("not allowed")
        } catch (e: IllegalArgumentException) {
            failed("argument ${e.message}")
        }
    }

    private fun request(session: CameraCaptureSession, cfg: CameraConfig) {
        try {
            val info = manager.getCameraCharacteristics(session.device.id)
            val builder = session.device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(surface ?: return)
            builder[CaptureRequest.CONTROL_MODE] = CaptureRequest.CONTROL_MODE_AUTO
            builder[CaptureRequest.CONTROL_AE_MODE] = CaptureRequest.CONTROL_AE_MODE_ON
            if (info[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES]?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true)
                builder[CaptureRequest.CONTROL_AF_MODE] = CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            val torch = cfg.torch && info[CameraCharacteristics.FLASH_INFO_AVAILABLE] == true
            builder[CaptureRequest.FLASH_MODE] = if (torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
            val ranges = info[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES].orEmpty()
            // A low minimum frame rate lets the camera expose longer in the dark.
            val range: Range<Int>? = if (cfg.boost) ranges.minWithOrNull(compareBy({ it.lower }, { it.upper }))
                else ranges.filter { it.upper <= 30 }.minWithOrNull(compareBy({ abs(it.upper - 20) }, { it.lower }))
            range?.let { builder[CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE] = it }
            if (cfg.boost) info[CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE]?.let {
                builder[CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION] = it.upper
            }
            session.setRepeatingRequest(builder.build(), null, handler)
        } catch (e: CameraAccessException) {
            failed("request ${e.reason}")
        } catch (e: IllegalStateException) {
            failed("closed")
        }
    }

    private fun onFrame(frame: VideoFrame) {
        val turn = if (facingFront) 360 - deviceOrientation else deviceOrientation
        val rotation = (sensorOrientation + turn) % 360
        val buffer = frame.buffer as? TextureBufferImpl ?: return
        // SurfaceTexture has already applied the sensor orientation. Undo it, WebRTC sends the rotation separately.
        val m = Matrix()
        m.preTranslate(0.5f, 0.5f)
        if (facingFront) m.preScale(-1f, 1f)
        m.preRotate(-sensorOrientation.toFloat())
        m.preTranslate(-0.5f, -0.5f)
        val upright = VideoFrame(buffer.applyTransformMatrix(m, buffer.width, buffer.height), rotation, frame.timestampNs)
        source.capturerObserver.onFrameCaptured(upright)
        upright.release()
    }

    companion object {
        const val WIDTH = 1024
        const val HEIGHT = 768
    }
}
