package dev.ronova.docforge

import android.content.Context
import android.content.Intent
import android.graphics.*
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.io.File
import kotlin.concurrent.thread
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import org.opencv.core.Point as CvPoint

/** Сканер: камера → авто-поиск углов листа (можно поправить пальцем) → выравнивание → OCR → Word/PDF. */
class ScanActivity : AppCompatActivity() {
    private val dir by lazy { File(cacheDir, "scan").apply { mkdirs() } }
    private val photo by lazy { File(dir, "photo.jpg") }
    private val pages get() = dir.listFiles { f -> f.name.startsWith("page") }.orEmpty().sortedBy { it.name }
    private lateinit var status: TextView
    private lateinit var area: FrameLayout
    private lateinit var buttons: LinearLayout

    private val camera = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok -> if (ok) load() }
    private val gallery = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) runCatching {
            contentResolver.openInputStream(uri)!!.use { i -> photo.outputStream().use { i.copyTo(it) } }
            load()
        }.onFailure { toast("Не удалось открыть фото") }
    }
    private val docx = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    private val saveDocx = registerForActivityResult(ActivityResultContracts.CreateDocument(docx)) { it?.let { u -> export(u, docx) } }
    private val savePdf = registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { it?.let { u -> export(u, "application/pdf") } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) dir.listFiles()?.forEach { it.delete() }
        check(OpenCVLoader.initLocal())
        status = TextView(this).apply { textSize = 16f; setPadding(32, 24, 32, 24) }
        area = FrameLayout(this)
        buttons = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 8, 32, 16) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(status)
            addView(area, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(buttons)
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
        showPages()
    }

    private fun button(label: String, action: () -> Unit) =
        buttons.addView(MaterialButton(this).apply { text = label; setOnClickListener { action() } }, -1, -2)

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun showPages() {
        val list = pages
        status.text = if (list.isEmpty()) "Снимите лист на контрастном фоне" else "Страниц: ${list.size}"
        area.removeAllViews()
        buttons.removeAllViews()
        list.lastOrNull()?.let { f -> area.addView(ImageView(this).apply { setImageBitmap(BitmapFactory.decodeFile(f.path)) }) }
        button("Снять камерой") {
            runCatching { camera.launch(FileProvider.getUriForFile(this, "$packageName.files", photo)) }
                .onFailure { toast("Камера не найдена") }
        }
        button("Из галереи") { gallery.launch("image/*") }
        if (list.isNotEmpty()) {
            button("Распознать и сохранить в Word") { saveDocx.launch("Скан.docx") }
            button("Распознать и сохранить в PDF") { savePdf.launch("Скан.pdf") }
            button("Удалить последнюю страницу") { list.last().delete(); showPages() }
        }
    }

    private fun load() {
        runCatching {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(photo.path, o)
            var sample = 1
            while (max(o.outWidth, o.outHeight) / sample > 3500) sample *= 2
            val raw = BitmapFactory.decodeFile(photo.path, BitmapFactory.Options().apply { inSampleSize = sample })!!
            val angle = when (ExifInterface(photo.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
            showCrop(rotate(raw, angle))
        }.onFailure { toast("Не удалось прочитать фото") }
    }

    private fun rotate(b: Bitmap, angle: Float) =
        Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(angle) }, true)

    private fun showCrop(bitmap: Bitmap) {
        status.text = "Проверьте углы листа, при необходимости перетащите"
        area.removeAllViews()
        buttons.removeAllViews()
        val view = CropView(this, bitmap, detect(bitmap))
        area.addView(view)
        button("Готово") {
            runCatching {
                File(dir, "page${System.currentTimeMillis()}.jpg").outputStream().use {
                    flatten(bitmap, view.points).compress(Bitmap.CompressFormat.JPEG, 95, it)
                }
            }.onFailure { toast("Не удалось выровнять лист") }
            showPages()
        }
        button("Повернуть на 90°") { showCrop(rotate(bitmap, 90f)) }
        button("Отмена") { showPages() }
    }

    /** Углы: левый верхний, правый верхний, правый нижний, левый нижний. */
    private fun detect(b: Bitmap): Array<PointF> {
        val src = Mat().also { Utils.bitmapToMat(b, it) }
        val k = 800.0 / max(b.width, b.height)
        val small = Mat()
        Imgproc.resize(src, small, Size(), k, k)
        Imgproc.cvtColor(small, small, Imgproc.COLOR_RGBA2GRAY)
        Imgproc.GaussianBlur(small, small, Size(5.0, 5.0), 0.0)
        val edges = Mat()
        Imgproc.Canny(small, edges, 50.0, 150.0)
        Imgproc.dilate(edges, edges, Mat.ones(3, 3, CvType.CV_8U))
        val contours = ArrayList<MatOfPoint>()
        Imgproc.findContours(edges, contours, Mat(), Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
        for (c in contours.sortedByDescending { Imgproc.contourArea(it) }.take(10)) {
            val curve = MatOfPoint2f(*c.toArray())
            val approx = MatOfPoint2f()
            Imgproc.approxPolyDP(curve, approx, 0.02 * Imgproc.arcLength(curve, true), true)
            val p = approx.toArray()
            if (p.size != 4 || Imgproc.contourArea(approx) < small.total() * 0.2) continue
            val q = p.map { PointF((it.x / k).toFloat(), (it.y / k).toFloat()) }
            val result = arrayOf(q.minBy { it.x + it.y }, q.maxBy { it.x - it.y }, q.maxBy { it.x + it.y }, q.minBy { it.x - it.y })
            if (result.distinct().size == 4) return result
        }
        val w = b.width.toFloat()
        val h = b.height.toFloat()
        return arrayOf(PointF(0f, 0f), PointF(w, 0f), PointF(w, h), PointF(0f, h))
    }

    /** Перспектива + выравнивание освещения (убирает тени). */
    private fun flatten(b: Bitmap, p: Array<PointF>): Bitmap {
        fun d(a: Int, c: Int) = hypot(p[a].x - p[c].x, p[a].y - p[c].y).toDouble()
        val w = max(d(0, 1), d(3, 2)).coerceAtLeast(50.0)
        val h = max(d(0, 3), d(1, 2)).coerceAtLeast(50.0)
        val from = MatOfPoint2f(*p.map { CvPoint(it.x.toDouble(), it.y.toDouble()) }.toTypedArray())
        val to = MatOfPoint2f(CvPoint(0.0, 0.0), CvPoint(w, 0.0), CvPoint(w, h), CvPoint(0.0, h))
        val src = Mat().also { Utils.bitmapToMat(b, it) }
        val out = Mat()
        Imgproc.warpPerspective(src, out, Imgproc.getPerspectiveTransform(from, to), Size(w, h))
        Imgproc.cvtColor(out, out, Imgproc.COLOR_RGBA2GRAY)
        val bg = Mat()
        Imgproc.resize(out, bg, Size(), 0.25, 0.25)
        Imgproc.dilate(bg, bg, Mat.ones(7, 7, CvType.CV_8U))
        Imgproc.medianBlur(bg, bg, 21)
        Imgproc.resize(bg, bg, out.size())
        Core.divide(out, bg, out, 255.0)
        return Bitmap.createBitmap(out.cols(), out.rows(), Bitmap.Config.ARGB_8888).also { Utils.matToBitmap(out, it) }
    }

    private fun export(uri: Uri, mime: String) {
        status.text = "Распознаю текст…"
        buttons.removeAllViews()
        val files = pages
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        thread {
            val result = runCatching {
                val blocks = ScanOcr.recognize(applicationContext, files)
                contentResolver.openOutputStream(uri, "wt")!!.use {
                    if (mime == docx) ScanOcr.writeDocx(blocks, it) else ScanOcr.writePdf(blocks, it)
                }
            }
            runOnUiThread {
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                showPages()
                result.onSuccess {
                    startActivity(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_VIEW)
                        .setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                }.onFailure { toast("Ошибка: ${it.message}") }
            }
        }
    }

    private class CropView(context: Context, val bitmap: Bitmap, val points: Array<PointF>) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0, 200, 120); strokeWidth = 6f }
        private var active = 0
        private val scale get() = min((width - 60f) / bitmap.width, (height - 60f) / bitmap.height)
        private val left0 get() = (width - bitmap.width * scale) / 2
        private val top0 get() = (height - bitmap.height * scale) / 2

        override fun onDraw(canvas: Canvas) {
            val s = scale
            canvas.drawBitmap(bitmap, null, RectF(left0, top0, left0 + bitmap.width * s, top0 + bitmap.height * s), paint)
            for (i in 0..3) {
                val a = points[i]
                val b = points[(i + 1) % 4]
                canvas.drawLine(left0 + a.x * s, top0 + a.y * s, left0 + b.x * s, top0 + b.y * s, paint)
                canvas.drawCircle(left0 + a.x * s, top0 + a.y * s, 24f, paint)
            }
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            val x = ((e.x - left0) / scale).coerceIn(0f, bitmap.width.toFloat())
            val y = ((e.y - top0) / scale).coerceIn(0f, bitmap.height.toFloat())
            if (e.action == MotionEvent.ACTION_DOWN) active = (0..3).minBy { hypot(points[it].x - x, points[it].y - y) }
            points[active].set(x, y)
            invalidate()
            return true
        }
    }
}
