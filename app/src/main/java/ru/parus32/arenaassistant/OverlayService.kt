package ru.parus32.arenaassistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class OverlayService : Service() {
    private lateinit var windowManager: WindowManager
    private var panel: LinearLayout? = null
    private var resultText: TextView? = null
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var worker: HandlerThread? = null
    private var ocrWorker: HandlerThread? = null
    private var ocrHandler: Handler? = null
    private var tess: TessBaseAPI? = null
    private val busy = AtomicBoolean(false)
    private val scanSequence = AtomicInteger(0)
    private val mainHandler = Handler(android.os.Looper.getMainLooper())
    // OCR runs only on demand: initial scan, explicit rescan, or after picking a card.
    private val scanRequested = AtomicBoolean(true)
    private var screenWidth = 0
    private var screenHeight = 0
    private var density = 1
    private var lastText = ""
    private var cardCatalog: CardCatalog? = null
    private var deckTracker: DeckTracker? = null
    private var deckStatusText: TextView? = null
    private var choiceButtons: LinearLayout? = null
    private var lastChoiceKey = ""
    private var lastScanAt = 0L

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIFICATION_ID, makeNotification())
        deckTracker = DeckTracker(this)
        showOverlay()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val code = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data = if (Build.VERSION.SDK_INT >= 33)
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        else @Suppress("DEPRECATION") intent?.getParcelableExtra(EXTRA_RESULT_DATA) as? Intent
        if (code != 0 && data != null && projection == null) startCapture(code, data)
        return START_NOT_STICKY
    }

    private fun makeNotification(): Notification {
        val channelId = "arena_assistant_overlay"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, "Arena Assistant", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, channelId) else Notification.Builder(this)
        return builder.setContentTitle("Arena Assistant RU")
            .setContentText("Локальное распознавание экрана активно")
            .setSmallIcon(android.R.drawable.ic_menu_info_details).setOngoing(true).build()
    }

    private fun initOcr(): Boolean {
        return try {
            val base = File(filesDir, "tesseract")
            val data = File(base, "tessdata")
            data.mkdirs()
            listOf("rus", "eng").forEach { lang ->
                val target = File(data, "$lang.traineddata")
                if (!target.exists() || target.length() < 100_000) {
                    assets.open("tessdata/$lang.traineddata").use { input ->
                        FileOutputStream(target).use { output -> input.copyTo(output) }
                    }
                }
            }
            // Tesseract is initialized separately for each card crop.
            // Reusing one native OCR instance repeatedly caused stalls on some devices.
            true
        } catch (e: Exception) {
            resultText?.post { resultText?.text = "Ошибка подготовки OCR: ${e.message}" }
            false
        }
    }

    private fun startCapture(code: Int, data: Intent) {
        try {
            cardCatalog = CardCatalog(this)
            val metrics = resources.displayMetrics
            screenWidth = metrics.widthPixels
            screenHeight = metrics.heightPixels
            density = metrics.densityDpi
            worker = HandlerThread("arena-screen-reader").also { it.start() }
            val handler = Handler(worker!!.looper)
            ocrWorker = HandlerThread("arena-ocr-worker").also { it.start() }
            ocrHandler = Handler(ocrWorker!!.looper)
            if (!initOcr()) return
            imageReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(code, data)
            projection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopSelf() }
            }, handler)
            virtualDisplay = projection?.createVirtualDisplay(
                "ArenaAssistantCapture", screenWidth, screenHeight, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface, null, handler
            )
            imageReader?.setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                if (!scanRequested.get()) { image.close(); return@setOnImageAvailableListener }
                val now = System.currentTimeMillis()
                if (now - lastScanAt < 1200L) { image.close(); return@setOnImageAvailableListener }
                if (!busy.compareAndSet(false, true)) { image.close(); return@setOnImageAvailableListener }
                scanRequested.set(false)
                lastScanAt = now
                val currentScan = scanSequence.incrementAndGet()
                mainHandler.postDelayed({
                    if (scanSequence.get() == currentScan && busy.compareAndSet(true, false)) {
                        scanSequence.incrementAndGet()
                        scanRequested.set(true)
                        ocrWorker?.quitSafely()
                        ocrWorker = HandlerThread("arena-ocr-recovery").also { it.start() }
                        ocrHandler = Handler(ocrWorker!!.looper)
                        resultText?.text = "Распознавание зависло и остановлено. Нажми «Скан», чтобы попробовать ещё раз."
                    }
                }, 45000L)
                try {
                    val bitmap = imageToBitmap(image)
                    image.close()
                    resultText?.post { resultText?.text = "Кадр получен. Передаю на распознавание…" }
                    val posted = ocrHandler?.post { processBitmap(bitmap, currentScan) } ?: false
                    if (!posted) {
                        bitmap.recycle()
                        busy.set(false)
                        resultText?.post { resultText?.text = "Ошибка: поток распознавания не запущен." }
                    }
                } catch (e: Exception) {
                    try { image.close() } catch (_: Exception) {}
                    busy.set(false)
                    resultText?.post { resultText?.text = "Ошибка получения кадра: " + (e.localizedMessage ?: e.javaClass.simpleName) }
                }
            }, handler)
            resultText?.text = "Экран подключён. Распознаю русские и английские названия…"
        } catch (e: Exception) {
            resultText?.text = "Не удалось начать захват экрана: ${e.message ?: "ошибка"}"
        }
    }

    private fun processBitmap(bitmap: Bitmap, scanId: Int) {
        try {
            resultText?.post { resultText?.text = "Изображение экрана получено. Анализирую…" }
            val text = recognizeCardTitles(bitmap)
            if (scanSequence.get() != scanId) return
            resultText?.post { resultText?.text = "Текст прочитан. Ищу совпадения в базе карт…" }
            val heroClass = getSharedPreferences("arena_assistant", MODE_PRIVATE).getString("hero_class", "any") ?: "any"
            val matchStartedAt = System.currentTimeMillis()
            val matches = cardCatalog?.findFromOcr(text, heroClass) { stage ->
                resultText?.post { resultText?.text = stage }
            }.orEmpty()
            val matchDuration = System.currentTimeMillis() - matchStartedAt
            val tracker = deckTracker
            val ranked = matches.sortedByDescending { it.score + (tracker?.synergyBonus(it) ?: 0) }
            val display = if (ranked.isNotEmpty()) {
                "КАРТЫ НА ЭКРАНЕ · РЕЙТИНГ ARENA\n" +
                    ranked.joinToString("\n") {
                        val bonus = tracker?.synergyBonus(it) ?: 0
                        "${it.name} — ${it.score} · ${it.scoreSource} ${if (bonus > 0) "(+$bonus колода)" else if (bonus < 0) "($bonus колода)" else ""}"
                    } +
                    "\n\nНажми кнопку с названием выбранной карты. Поправка по кривой и племенам приблизительная."
            } else {
                "Пока не вижу названия карт.\nОткрой экран выбора трёх карт Арены и подожди пару секунд. Если не помогло — проверь выбранный класс в главном окне.\n\nТекст, который удалось прочитать: ${text.replace(Regex("\\s+"), " ").take(180).ifBlank { "ничего не распознано" }}"
            }
            updateChoiceButtons(ranked)
            deckStatusText?.post { deckStatusText?.text = tracker?.summary() ?: "Колода: 0/30" }
            lastText = display
            resultText?.post { resultText?.text = "$display\n\nПоиск завершён за ${matchDuration} мс." }
        } catch (e: Exception) {
            resultText?.post { resultText?.text = "Ошибка обработки кадра: " + (e.localizedMessage ?: e.javaClass.simpleName) }
        } finally {
            bitmap.recycle()
            if (scanSequence.get() == scanId) busy.set(false)
        }
    }

    private fun recognizeCardTitles(source: Bitmap): String {
        // Диагностируем каждый этап отдельно: так видно, где именно блокируется native OCR.
        val base = File(filesDir, "tesseract")
        var crop: Bitmap? = null
        var scaled: Bitmap? = null
        var api: TessBaseAPI? = null
        try {
            resultText?.post { resultText?.text = "Этап 1/4: готовлю область с картами…" }
            val top = (source.height * 0.10f).toInt().coerceIn(0, source.height - 1)
            val bottom = (source.height * 0.90f).toInt().coerceIn(top + 1, source.height)
            crop = Bitmap.createBitmap(source, 0, top, source.width, bottom - top)
            val scale = minOf(1.5f, 1900f / crop.width, 1400f / crop.height)
            val targetWidth = (crop.width * scale).toInt().coerceAtLeast(1)
            val targetHeight = (crop.height * scale).toInt().coerceAtLeast(1)
            scaled = Bitmap.createScaledBitmap(crop, targetWidth, targetHeight, true)

            resultText?.post { resultText?.text = "Этап 2/4: запускаю русский и английский OCR…" }
            val engine = TessBaseAPI()
            api = engine
            if (!engine.init(base.absolutePath, "rus+eng")) {
                throw IllegalStateException("Не удалось запустить русский OCR")
            }

            resultText?.post { resultText?.text = "Этап 3/4: читаю названия карт…" }
            // Each segmentation mode must start a fresh recognition pass.
            // Changing PSM after getUTF8Text() alone can return Tesseract's cached
            // first result, so re-submit the image before the second pass.
            engine.setPageSegMode(11)
            engine.setImage(scaled)
            val sparseText = engine.getUTF8Text().orEmpty()

            engine.setPageSegMode(6)
            engine.setImage(scaled)
            val blockText = engine.getUTF8Text().orEmpty()
            resultText?.post { resultText?.text = "Этап 4/4: объединяю результаты двух проходов OCR…" }
            return (sparseText + "\n" + blockText).trim()
        } finally {
            try { api?.recycle() } catch (_: Exception) {}
            scaled?.recycle()
            crop?.recycle()
        }
    }

    private fun enhanceForOcr(source: Bitmap): Bitmap {
        val width = (source.width * 1.5f).toInt().coerceAtLeast(1)
        val height = (source.height * 1.5f).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(source, width, height, true)
        val pixels = IntArray(width * height)
        scaled.getPixels(pixels, 0, width, 0, 0, width, height)
        for (i in pixels.indices) {
            val color = pixels[i]
            val r = Color.red(color)
            val g = Color.green(color)
            val b = Color.blue(color)
            val gray = (0.299 * r + 0.587 * g + 0.114 * b).toInt()
            val contrast = ((gray - 128) * 1.65 + 128).toInt().coerceIn(0, 255)
            pixels[i] = Color.rgb(contrast, contrast, contrast)
        }
        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        output.setPixels(pixels, 0, width, 0, 0, width, height)
        scaled.recycle()
        return output
    }

    private fun updateChoiceButtons(matches: List<ArenaCard>) {
        val key = matches.joinToString("|") { it.name }
        if (key == lastChoiceKey) return
        lastChoiceKey = key
        choiceButtons?.post {
            val container = choiceButtons ?: return@post
            container.removeAllViews()
            matches.forEach { card ->
                container.addView(Button(this).apply {
                    text = "ВЗЯТЬ\n${card.name}\n${card.score}/100"
                    textSize = 11f
                    maxLines = 2
                    setPadding(3, 3, 3, 3)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    setOnClickListener {
                        val added = deckTracker?.add(card) ?: false
                        deckStatusText?.text = if (added) deckTracker?.summary() else "Колода уже 30/30"
                        if (added) {
                            isEnabled = false
                            scanRequested.set(true)
                            resultText?.text = "Карта добавлена. Жду следующий выбор — распознаю автоматически."
                        }
                    }
                })
            }
        }
    }

    private fun imageToBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val buffer: ByteBuffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val paddedWidth = screenWidth + (rowStride - pixelStride * screenWidth) / pixelStride
        val padded = Bitmap.createBitmap(paddedWidth, screenHeight, Bitmap.Config.ARGB_8888)
        padded.copyPixelsFromBuffer(buffer)
        val cropped = Bitmap.createBitmap(padded, 0, 0, screenWidth, screenHeight)
        padded.recycle()
        return cropped
    }

    private fun showOverlay() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            minimumWidth = (resources.displayMetrics.density * 280).toInt()
            setPadding(14, 10, 14, 10)
            setBackgroundColor(Color.argb(242, 25, 29, 38))
        }
        val header = TextView(this).apply {
            text = "ARENA ASSISTANT RU  ⋮"
            setTextColor(Color.WHITE); textSize = 14f; setPadding(0, 4, 0, 8)
        }
        root.addView(header)
        resultText = TextView(this).apply {
            text = "Ожидаю разрешение на распознавание экрана…"
            setTextColor(Color.WHITE); textSize = 14f; setPadding(0, 4, 0, 8)
        }
        root.addView(resultText)
        deckStatusText = TextView(this).apply {
            text = deckTracker?.summary() ?: "Колода: 0/30"
            setTextColor(Color.LTGRAY); textSize = 10f; setPadding(0, 4, 0, 6)
        }
        root.addView(deckStatusText)
        choiceButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        root.addView(choiceButtons)
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        controls.addView(Button(this).apply {
            text = "Скан"
            textSize = 10f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                scanRequested.set(true)
                lastScanAt = 0L
                resultText?.text = "Запрошено новое распознавание…"
            }
        })
        controls.addView(Button(this).apply {
            text = "Назад"
            textSize = 10f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                deckTracker?.removeLast()
                deckStatusText?.text = deckTracker?.summary() ?: "Колода: 0/30"
                lastChoiceKey = ""
                lastText = ""
                scanRequested.set(true)
            }
        })
        controls.addView(Button(this).apply {
            text = "Новая"
            textSize = 10f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                deckTracker?.clear()
                deckStatusText?.text = deckTracker?.summary() ?: "Колода: 0/30"
                lastChoiceKey = ""
                lastText = ""
                scanRequested.set(true)
            }
        })
        controls.addView(Button(this).apply {
            text = "Стоп"
            textSize = 10f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { stopSelf() }
        })
        root.addView(controls, 1)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            type, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.END; x = 16; y = 180 }
        header.setOnTouchListener(object : View.OnTouchListener {
            private var sx = 0; private var sy = 0; private var tx = 0f; private var ty = 0f
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> { sx = params.x; sy = params.y; tx = e.rawX; ty = e.rawY; return true }
                    MotionEvent.ACTION_MOVE -> {
                        params.x = sx - (e.rawX - tx).toInt()
                        params.y = sy + (e.rawY - ty).toInt()
                        windowManager.updateViewLayout(root, params); return true
                    }
                }
                return e.action == MotionEvent.ACTION_UP
            }
        })
        windowManager.addView(root, params)
        panel = root
    }

    override fun onDestroy() {
        projection?.stop()
        virtualDisplay?.release()
        imageReader?.close()
        val thread = worker
        thread?.quitSafely()
        val ocrThread = ocrWorker
        ocrThread?.quitSafely()
        try { thread?.join(1000); ocrThread?.join(1000) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        tess?.recycle()
        panel?.let { if (::windowManager.isInitialized) windowManager.removeView(it) }
        panel = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val EXTRA_RESULT_CODE = "projection_result_code"
        const val EXTRA_RESULT_DATA = "projection_result_data"
        private const val NOTIFICATION_ID = 3201
    }
}
