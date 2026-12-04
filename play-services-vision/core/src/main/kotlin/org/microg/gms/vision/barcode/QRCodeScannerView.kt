/**
 * SPDX-FileCopyrightText: 2025 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.vision.barcode

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.content.res.use
import com.google.common.util.concurrent.ListenableFuture
import com.google.mlkit.vision.barcode.internal.Barcode
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import org.microg.gms.vision.core.R
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

@RequiresApi(21)
class QRCodeScannerView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private var cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private lateinit var cameraProviderFuture: ListenableFuture<ProcessCameraProvider>
    private var onQRCodeScanned: ((Barcode?) -> Unit)? = null
    private val previewView: PreviewView = PreviewView(context).apply {
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
    }

    init {
        val frameColor = context.obtainStyledAttributes(attrs, R.styleable.QRCodeScannerView, defStyleAttr, 0).use {
            it.getColor(R.styleable.QRCodeScannerView_frameColor, Color.WHITE)
        }
        addView(previewView)
        addView(ScanOverlayView(context, frameColor))
    }

    fun startScanner(onScanned: (Barcode?) -> Unit) {
        this.onQRCodeScanned = onScanned
        startCamera()
    }

    private fun startCamera() {
        cameraProviderFuture = ProcessCameraProvider.getInstance(context)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()

            val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }

            val imageAnalyzer = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build().also {
                it.setAnalyzer(cameraExecutor, QRCodeAnalyzer { result ->
                    post { onQRCodeScanned?.invoke(result) }
                })
            }

            val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA

            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(context as androidx.lifecycle.LifecycleOwner, cameraSelector, preview, imageAnalyzer)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }, ContextCompat.getMainExecutor(context))
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        cameraExecutor.shutdown()
    }
}

/**
 * Scan frame over the camera preview: four rounded corner brackets in one color, with round
 * line ends, sized in dp so they look the same on every screen density.
 */
private class ScanOverlayView(context: Context, frameColor: Int) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val cornerLength = 40f * density
    private val cornerRadius = 16f * density
    private val paint = Paint().apply {
        isAntiAlias = true
        color = frameColor
        strokeWidth = 4f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        style = Paint.Style.STROKE
    }
    private val path = Path()
    private val arc = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val frameSize = width.coerceAtMost(height) * 0.6f
        val left = (width - frameSize) / 2f
        val top = (height - frameSize) / 2f
        val right = left + frameSize
        val bottom = top + frameSize

        // Each corner: along one edge, around the rounded corner, along the other edge
        path.reset()
        corner(left, top, 1f, 1f)
        corner(right, top, -1f, 1f)
        corner(right, bottom, -1f, -1f)
        corner(left, bottom, 1f, -1f)
        canvas.drawPath(path, paint)
    }

    /** Corner at ([x], [y]); [dx]/[dy] (1 or -1) point into the frame. */
    private fun corner(x: Float, y: Float, dx: Float, dy: Float) {
        val d = 2 * cornerRadius
        arc.set(
            if (dx > 0) x else x - d, if (dy > 0) y else y - d,
            if (dx > 0) x + d else x, if (dy > 0) y + d else y
        )
        path.moveTo(x, y + dy * cornerLength)
        // The arc starts where the vertical edge meets it (left side 180, right side 0 degrees)
        // and turns toward the horizontal edge
        path.arcTo(arc, if (dx > 0) 180f else 0f, 90f * if (dx * dy > 0) 1f else -1f, false)
        path.lineTo(x + dx * cornerLength, y)
    }
}

@RequiresApi(21)
private class QRCodeAnalyzer(private val onQRCodeScanned: (Barcode?) -> Unit) : ImageAnalysis.Analyzer {

    private val reader = MultiFormatReader().apply {
        setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
    }

    override fun analyze(image: ImageProxy) {
        val buffer = image.planes[0].buffer
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)

        val source = PlanarYUVLuminanceSource(bytes, image.width, image.height, 0, 0, image.width, image.height, false)
        val binaryBitmap = BinaryBitmap(HybridBinarizer(source))

        try {
            val result = reader.decode(binaryBitmap)
            onQRCodeScanned(result.toMlKit())
        } catch (e: NotFoundException) {
            onQRCodeScanned(null)
        } finally {
            image.close()
        }
    }
}
