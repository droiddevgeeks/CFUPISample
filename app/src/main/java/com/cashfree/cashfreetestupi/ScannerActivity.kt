package com.cashfree.cashfreetestupi

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.util.Size
import android.view.MotionEvent
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.cashfree.cashfreetestupi.databinding.ActivityScannerBinding
import com.cashfree.cashfreetestupi.model.UpiPayment
import com.google.android.gms.tasks.Tasks
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class ScannerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityScannerBinding
    private lateinit var analysisExecutor: ExecutorService
    private val barcodeScanner: BarcodeScanner by lazy {
        BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                .build()
        )
    }

    private var camera: Camera? = null
    private var isCameraStarted = false
    private var isFlashOn = false
    private var scanLineAnimator: ValueAnimator? = null

    /** True while a scanned code is being handled; further frames are ignored. */
    private val isHandlingResult = AtomicBoolean(false)
    /** Only touched on the single analysis thread. */
    private var frameCounter = 0

    /**
     * Exposure compensation indices to cycle through while nothing decodes. A QR on a dark
     * screen makes auto-exposure brighten the scene, which blows out the white modules and
     * swallows the thin black ones; stepping exposure down brings them back.
     */
    @Volatile private var exposureSteps = intArrayOf(0)
    private var exposureStep = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityScannerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        padForSystemBars()
        analysisExecutor = Executors.newSingleThreadExecutor()

        binding.overlay.frameSizeRatio = FRAME_SIZE
        binding.overlay.frameVerticalBias = FRAME_VERTICAL_BIAS
        binding.overlay.onFrameChanged = ::positionScanLine

        binding.btnPasteLink.setOnClickListener { showPasteLinkDialog() }
        binding.btnFlash.setOnClickListener { toggleFlash() }
        binding.btnFlash.visibility = View.GONE // shown once we know the camera has a flash unit
        binding.btnAllowCamera.setOnClickListener { onAllowCameraClicked() }

        if (hasCameraPermission()) startCamera() else requestCameraPermission()
    }

    override fun onResume() {
        super.onResume()
        // User may have granted the permission from system settings.
        if (!isCameraStarted && hasCameraPermission()) startCamera()
        isHandlingResult.set(false)
        scanLineAnimator?.start()
    }

    override fun onPause() {
        scanLineAnimator?.cancel()
        if (isFlashOn) toggleFlash()
        super.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        analysisExecutor.shutdown()
        barcodeScanner.close()
    }

    // region Camera + ML Kit

    private fun startCamera() {
        isCameraStarted = true
        binding.layoutPermission.visibility = View.GONE

        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = runCatching { providerFuture.get() }.getOrElse {
                showSnackbar(getString(R.string.camera_error, it.message ?: "unknown"))
                return@addListener
            }

            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(binding.previewView.surfaceProvider)
            }
            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                Size(1920, 1080),
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                            )
                        )
                        .build()
                )
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also { it.setAnalyzer(analysisExecutor, ::analyzeFrame) }

            try {
                provider.unbindAll()
                camera = provider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis
                )
                binding.btnFlash.visibility =
                    if (camera?.cameraInfo?.hasFlashUnit() == true) View.VISIBLE else View.GONE
                enableTapToFocus()
                exposureSteps = exposureStepsFor(camera!!)
            } catch (e: Exception) {
                showSnackbar(getString(R.string.camera_error, e.message ?: "unknown"))
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @OptIn(ExperimentalGetImage::class)
    private fun analyzeFrame(imageProxy: ImageProxy) {
        val mediaImage = imageProxy.image
        if (mediaImage == null || isHandlingResult.get()) {
            imageProxy.close()
            return
        }
        // QRs on a dark screen (e.g. the checkout page in dark mode) have no white border and
        // bleed on camera, so decoders can't find them. Every other frame we redraw the QR
        // cleanly on white (see QuietZoneFixer), and we keep stepping exposure down while
        // nothing scans, since a darker exposure stops the white modules blowing out.
        if (++frameCounter % EXPOSURE_CYCLE_FRAMES == 0) cycleExposure()
        if (frameCounter % 2 == 1) {
            val width = imageProxy.width
            val height = imageProxy.height
            val luma = copyLuma(imageProxy, width, height)
            imageProxy.close()
            val cut = QuietZoneFixer.CUTS[(frameCounter / 2) % QuietZoneFixer.CUTS.size]
            val repaired = QuietZoneFixer.fix(luma, width, height, cut) ?: return
            val task = barcodeScanner.process(InputImage.fromBitmap(repaired, 0))
            runCatching { Tasks.await(task) }
            if (task.isSuccessful) runOnUiThread { onBarcodes(task.result) }
            return
        }

        val input = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
        barcodeScanner.process(input)
            .addOnSuccessListener(::onBarcodes)
            .addOnFailureListener { Log.e(TAG, "ML Kit failed", it) }
            .addOnCompleteListener { imageProxy.close() }
    }

    /** 0 EV, then about -1 EV and -2 EV, within what the camera supports. */
    private fun exposureStepsFor(cam: Camera): IntArray {
        val state = cam.cameraInfo.exposureState
        if (!state.isExposureCompensationSupported) return intArrayOf(0)
        val perEv = (1f / state.exposureCompensationStep.toFloat()).roundToInt().coerceAtLeast(1)
        val min = state.exposureCompensationRange.lower
        return intArrayOf(0, maxOf(min, -perEv), maxOf(min, -2 * perEv)).distinct().toIntArray()
    }

    /** Called on the analysis thread when a cycle passes without a successful scan. */
    private fun cycleExposure() {
        val steps = exposureSteps
        if (steps.size < 2) return
        exposureStep = (exposureStep + 1) % steps.size
        camera?.cameraControl?.setExposureCompensationIndex(steps[exposureStep])
    }

    private fun onBarcodes(barcodes: List<Barcode>) {
        val value = barcodes.firstNotNullOfOrNull { it.rawValue?.takeIf(String::isNotBlank) }
        if (value != null && isHandlingResult.compareAndSet(false, true)) {
            handleScanResult(value)
        }
    }

    /** Copies the Y (luma) plane into a tightly packed array, dropping row padding. */
    private fun copyLuma(imageProxy: ImageProxy, width: Int, height: Int): ByteArray {
        val plane = imageProxy.planes[0]
        val buffer = plane.buffer.duplicate().apply { rewind() }
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val out = ByteArray(width * height)
        if (pixelStride == 1 && rowStride == width) {
            buffer.get(out, 0, width * height)
            return out
        }
        val row = ByteArray(rowStride)
        for (y in 0 until height) {
            buffer.position(y * rowStride)
            val len = minOf(rowStride, buffer.remaining())
            buffer.get(row, 0, len)
            if (pixelStride == 1) {
                System.arraycopy(row, 0, out, y * width, width)
            } else {
                for (x in 0 until width) out[y * width + x] = row[x * pixelStride]
            }
        }
        return out
    }

    /** Runs on the main thread (ML Kit delivers listeners there). */
    private fun handleScanResult(text: String) {
        val uri = runCatching { Uri.parse(text.trim()) }.getOrNull()
        if (UpiPayment.isSupported(uri)) {
            openPayment(uri!!)
        } else {
            showSnackbar(getString(R.string.not_upi_qr_with_value, text.take(80)))
            binding.root.postDelayed({ isHandlingResult.set(false) }, RESCAN_DELAY_MS)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun enableTapToFocus() {
        binding.overlay.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                val point = binding.previewView.meteringPointFactory.createPoint(event.x, event.y)
                camera?.cameraControl?.startFocusAndMetering(
                    FocusMeteringAction.Builder(point).build()
                )
            }
            true
        }
    }

    private fun toggleFlash() {
        val cam = camera ?: return
        if (!cam.cameraInfo.hasFlashUnit()) return
        isFlashOn = !isFlashOn
        cam.cameraControl.enableTorch(isFlashOn)
        binding.btnFlash.setImageResource(
            if (isFlashOn) R.drawable.ic_flash_on else R.drawable.ic_flash_off
        )
    }

    private fun openPayment(uri: Uri) {
        startActivity(Intent(Intent.ACTION_VIEW, uri, this, PaymentActivity::class.java))
    }

    // endregion

    // region Scan line

    private fun positionScanLine(frame: RectF) {
        val inset = dp(18)
        binding.scanLine.apply {
            layoutParams = (layoutParams as FrameLayout.LayoutParams).apply {
                width = (frame.width() - inset * 2).roundToInt()
            }
            translationX = frame.left + inset
            visibility = View.VISIBLE
        }
        binding.tvHint.apply {
            translationY = frame.bottom + dp(20)
            visibility = View.VISIBLE
        }

        scanLineAnimator?.cancel()
        scanLineAnimator = ValueAnimator.ofFloat(frame.top + inset, frame.bottom - inset).apply {
            duration = SCAN_LINE_DURATION_MS
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { binding.scanLine.translationY = it.animatedValue as Float }
            start()
        }
    }

    // endregion

    // region Paste link

    private fun showPasteLinkDialog() {
        val inputLayout = TextInputLayout(this).apply {
            hint = getString(R.string.paste_link_hint)
            setPadding(dp(20).toInt(), dp(8).toInt(), dp(20).toInt(), 0)
        }
        val input = TextInputEditText(inputLayout.context).apply {
            maxLines = 4
            setText(clipboardUpiLink().orEmpty())
        }
        inputLayout.addView(input)

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.paste_link_title)
            .setView(inputLayout)
            .setPositiveButton(R.string.continue_label, null)
            .setNegativeButton(R.string.cancel, null)
            .show()

        // Override so the dialog stays open on invalid input.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val uri = runCatching { Uri.parse(input.text.toString().trim()) }.getOrNull()
            if (UpiPayment.isSupported(uri)) {
                dialog.dismiss()
                openPayment(uri!!)
            } else {
                inputLayout.error = getString(R.string.paste_link_invalid)
            }
        }
    }

    private fun clipboardUpiLink(): String? {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val text = clipboard?.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
        return text?.takeIf { UpiPayment.isSupported(runCatching { Uri.parse(it) }.getOrNull()) }
    }

    // endregion

    // region Permission

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestCameraPermission() {
        ActivityCompat.requestPermissions(
            this, arrayOf(Manifest.permission.CAMERA), CAMERA_PERMISSION_REQUEST
        )
    }

    private fun onAllowCameraClicked() {
        if (ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.CAMERA)) {
            requestCameraPermission()
        } else {
            // Permanently denied: the system dialog won't show again.
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.fromParts("package", packageName, null))
            )
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != CAMERA_PERMISSION_REQUEST) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            binding.layoutPermission.visibility = View.VISIBLE
            binding.btnAllowCamera.setText(
                if (ActivityCompat.shouldShowRequestPermissionRationale(
                        this, Manifest.permission.CAMERA
                    )
                ) R.string.allow_camera else R.string.open_settings
            )
        }
    }

    // endregion

    private fun showSnackbar(message: String) {
        Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG).show()
    }

    private fun dp(value: Int) = value * resources.displayMetrics.density

    private companion object {
        const val TAG = "UPIScan"
        const val CAMERA_PERMISSION_REQUEST = 101
        const val FRAME_SIZE = 0.68f
        const val FRAME_VERTICAL_BIAS = 0.3f
        const val SCAN_LINE_DURATION_MS = 1800L
        const val RESCAN_DELAY_MS = 1500L

        /** ~1.2 s at 30 fps: how long each exposure step gets before trying the next. */
        const val EXPOSURE_CYCLE_FRAMES = 36
    }

}
