package com.productionboard.scanner.live

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.*
import android.text.TextUtils
import android.view.ContextThemeWrapper
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.productionboard.scanner.MainActivity
import com.productionboard.scanner.ocr.OCRResult
import com.productionboard.scanner.ocr.TesseractOCRProvider
import com.productionboard.scanner.processing.OcrPreprocessor
import com.productionboard.scanner.domain.FieldResult
import com.productionboard.scanner.domain.ReviewRow
import com.productionboard.scanner.report.EmailGenerator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.time.LocalDate

private val customers = listOf("LG&E", "Mortensen", "AEP", "ITC", "ONCOR", "ATC", "DUKE", "B+V", "Other / unknown")
private val stages = listOf("Unknown", "H/W", "DC", "AC", "COMMS", "TS", "FAT", "AT", "Complete")

@Serializable
data class LiveJob(val number: String, val customer: String, val queue: String = "Left",
    val stage: String = "Unknown", val team: String = "", val ship: String = "",
    val days: String = "", val notes: String = "")

class LiveBoardActivity : ComponentActivity() {
    private val prefs by lazy { getSharedPreferences("live_board", MODE_PRIVATE) }
    private val jobs = mutableListOf<LiveJob>()
    private val consensus = ScanConsensus()
    private lateinit var root: LinearLayout
    private lateinit var body: LinearLayout
    private var previewView: PreviewView? = null
    private var guideView: View? = null
    private val lightContext by lazy { ContextThemeWrapper(this, android.R.style.Theme_Material_Light_NoActionBar) }
    private var provider: ProcessCameraProvider? = null
    private var status: TextView? = null
    private var countView: TextView? = null
    private var candidateView: TextView? = null
    private var recentView: TextView? = null
    private val recent = ArrayDeque<String>()
    private var captureFile: java.io.File? = null
    private var permissionForPhoto = false
    private var candidate: String? = null
    private var customer = customers.first()
    private var queue = "Left"
    private var page = "Scan"
    private var running = false
    private var epoch = 0
    private var cameraGeneration = 0
    private var storageOk = true
    private var wholeBoard = false
    private var boardCandidates = emptyList<BoardCandidate>()
    private var photoBusy = false
    private val photoPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if(uri != null) scanPhoto(uri)
    }
    private val takePhoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val file = captureFile
        captureFile = null
        if (ok && file != null && file.exists()) scanPhotoFile(file)
        else { file?.delete(); status?.text = "Photo canceled. Start camera to resume scanning." }
    }
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        val forPhoto=permissionForPhoto
        permissionForPhoto=false
        if (it && page == "Scan") { if(forPhoto) captureBoardPhoto() else startCamera() }
        else status?.text = "Camera permission denied or scanner closed."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        captureFile = savedInstanceState?.getString("pendingPhoto")?.let { java.io.File(it) }
        try {
            jobs.addAll(Json.decodeFromString<List<LiveJob>>(prefs.getString("jobs", "[]") ?: "[]"))
        } catch (e: Exception) {
            storageOk = false
            Toast.makeText(this, "Saved board could not be decoded. Changes will not overwrite it.", Toast.LENGTH_LONG).show()
        }
        root = column().apply { setBackgroundColor(Color.WHITE); setPadding(dp(12), dp(12), dp(12), dp(12)) }
        root.addView(label("Production Board", 24f))
        root.addView(row().apply {
            for (tab in listOf("Scan", "Board", "Analytics")) addView(button(tab) { show(tab) }, LinearLayout.LayoutParams(0, -2, 1f))
        })
        body = column()
        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        show("Scan")
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                val ocr = TesseractOCRProvider(applicationContext)
                var ready = false
                try {
                    while (true) {
                        if (!running || page != "Scan") { delay(200); continue }
                        if (!ready) {
                            ocr.initialize()
                            ready = true
                        }
                        val view = previewView
                        val version = epoch
                        val selected = customer
                        if (view == null || view.width < 16 || view.height < 16 || view.previewStreamState.value != PreviewView.StreamState.STREAMING) {
                            delay(300); continue
                        }
                        val frame = try { view.bitmap } catch (e: IllegalArgumentException) {
                            consensus.reset(); delay(300); continue
                        }
                        if (frame == null) { delay(300); continue }
                        if (frame.width < 16 || frame.height < 16) { frame.recycle(); delay(300); continue }
                        if (wholeBoard) {
                            val found = try { BoardFrameScanner(ocr).scan(frame) } catch (e: CancellationException) { throw e } catch (e: IllegalArgumentException) { status?.text="Frame not ready; retrying…"; delay(300); continue } finally { frame.recycle() }
                            if (version == epoch && running && page == "Scan" && wholeBoard) {
                                clearCandidates()
                                boardCandidates=found
                                guideView?.invalidate()
                                candidateView?.text="${found.size} magnet candidates · review before adding"
                                status?.text="Whole-board scan · updating automatically"
                            } else found.forEach { it.crop.recycle() }
                            delay(2500)
                            continue
                        }
                        val result = try { readNumber(ocr, frame) } catch (e: CancellationException) { throw e } catch (e: IllegalArgumentException) {
                            consensus.reset(); status?.text = "Frame not ready; retrying…"; delay(300); continue
                        } finally { frame.recycle() }
                        if (version == epoch && running && page == "Scan") {
                            val number = result.text.trim().replace(Regex("[ \\t]+"), "")
                            candidate = number.takeIf(::validJobNumber)
                            candidateView?.text = if (candidate != null) "OCR: $candidate · ${result.confidence.toInt()}% confidence" else "OCR: no valid five-digit number · ${result.confidence.toInt()}%"
                            if (candidate != null && result.confidence >= 65f && jobs.any { it.number == candidate }) {
                                consensus.reset()
                                status?.text = "$candidate already on board · show next magnet"
                            } else {
                                val accepted = consensus.observe(result.text, result.confidence, selected)
                                if (accepted != null) {
                                    if(addJob(accepted, selected, queue)) {
                                        guideView?.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                                    }
                                    consensus.reset()
                                } else status?.text = "Scanning · hold five digits inside the guide"
                            }
                        }
                        delay(200)
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    stopCamera()
                    status?.text = "OCR stopped: ${e.message ?: e.javaClass.simpleName}. Reopen this screen/app to retry."
                } finally { consensus.reset(); candidate = null; ocr.close() }
            }
        }
    }

    private suspend fun readNumber(ocr: TesseractOCRProvider, frame: Bitmap): OCRResult = withContext(Dispatchers.Default) {
        require(frame.width >= 16 && frame.height >= 16)
        val x = (frame.width * .12).toInt()
        val y = (frame.height * .36).toInt()
        val w = (frame.width * .76).toInt().coerceAtLeast(1)
        val h = (frame.height * .28).toInt().coerceAtLeast(1)
        val crop = Bitmap.createBitmap(frame, x, y, w, h)
        val scaled = if (crop.width < 600) Bitmap.createScaledBitmap(crop, 600, (crop.height * 600f / crop.width).toInt().coerceAtLeast(3), true) else crop
        try {
            suspend fun variant(adaptive: Boolean): OCRResult {
                val cleaned = if (adaptive) OcrPreprocessor.adaptive(scaled) else OcrPreprocessor.otsu(scaled)
                return try { ocr.recognize(cleaned, "0123456789") } finally { cleaned.recycle() }
            }
            val first = variant(false)
            if (validJobNumber(first.text.trim().replace(Regex("[ \\t]+"), "")) && first.confidence >= 65f) first
            else {
                val second = variant(true)
                val a = validJobNumber(first.text.trim().replace(Regex("[ \\t]+"), ""))
                val b = validJobNumber(second.text.trim().replace(Regex("[ \\t]+"), ""))
                if ((b && !a) || (a == b && second.confidence > first.confidence)) second else first
            }
        } finally {
            if (scaled !== crop) scaled.recycle()
            if (crop !== frame) crop.recycle()
        }
    }

    private fun startCamera() {
        if (page != "Scan" || photoBusy) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            permissionForPhoto=false; permission.launch(Manifest.permission.CAMERA); return
        }
        running = true; epoch++; cameraGeneration++; consensus.reset(); candidate = null
        status?.text = "Starting camera and offline OCR..."
        val version = cameraGeneration
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (!running || page != "Scan" || version != cameraGeneration || isDestroyed) return@addListener
            try {
                provider = future.get()
                val view = previewView ?: return@addListener
                val preview = Preview.Builder().build()
                preview.setSurfaceProvider(view.surfaceProvider)
                provider?.unbindAll()
                provider?.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview)
            } catch (e: Exception) {
                stopCamera()
                status?.text = "Camera error: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }
    private fun stopCamera() {
        running = false; epoch++; cameraGeneration++; consensus.reset(); candidate = null
        provider?.unbindAll()
        status?.text = "Camera stopped"
    }

    private fun show(tab: String) {
        stopCamera()
        page = tab
        body.removeAllViews()
        previewView = null; guideView = null; status = null; candidateView = null; countView = null; recentView = null
        when (tab) { "Scan" -> scanner(); "Board" -> board(); else -> analytics() }
    }

    private fun spinner(values: List<String>, selected: String, changed: (String) -> Unit): Spinner =
        Spinner(lightContext).apply {
            adapter = ArrayAdapter(lightContext, android.R.layout.simple_spinner_item, values).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            setSelection(values.indexOf(selected).coerceAtLeast(0))
            onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) {}
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) { changed(values[position]) }
            }
        }

    private fun scanner() {
        val panel = column()
        body.addView(ScrollView(this).apply { isFillViewport = true; addView(panel) }, LinearLayout.LayoutParams(-1,0,1f))
        panel.addView(label("Live scan · show magnets one after another", 18f))
        panel.addView(label("Select customer, then aim at the five digits. Or import a board photo.", 14f))
        panel.addView(CheckBox(lightContext).apply { setTextColor(Color.rgb(22,42,63)); text="Whole board (continuous detection)"; isChecked=wholeBoard; setOnCheckedChangeListener { _, checked -> wholeBoard=checked; guideView?.invalidate(); epoch++; consensus.reset(); candidate=null; clearCandidates(); candidateView?.text="OCR: waiting"; status?.text=if(checked) "Aim at entire board" else "Aim at five digits" } })
        panel.addView(row().apply {
            addView(spinner(customers, customer) { if (customer != it) { customer = it; epoch++; consensus.reset(); candidate = null } }, LinearLayout.LayoutParams(0,-2,2f))
            addView(spinner(listOf("Left","Right"), queue) { if (queue != it) { queue = it; epoch++; consensus.reset(); candidate = null } }, LinearLayout.LayoutParams(0,-2,1f))
        })
        val view = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        previewView = view
        val frame = FrameLayout(this)
        frame.addView(view, FrameLayout.LayoutParams(-1,-1))
        val guide = object: View(this) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.GREEN; style = Paint.Style.STROKE; strokeWidth = dp(3).toFloat() }
            override fun onDraw(canvas: Canvas) {
                if (!wholeBoard) canvas.drawRect(width * .12f, height * .36f, width * .88f, height * .64f, paint)
                else for (item in boardCandidates) {
                    val b=item.box
                    canvas.drawRect((b.x*width).toFloat(),(b.y*height).toFloat(),((b.x+b.w)*width).toFloat(),((b.y+b.h)*height).toFloat(),paint)
                }
            }
        }
        guideView=guide
        frame.addView(guide, FrameLayout.LayoutParams(-1,-1))
        frame.setBackgroundColor(Color.rgb(17,32,46))
        panel.addView(frame, LinearLayout.LayoutParams(-1,dp(260)))
        status = label("Press Start camera", 15f).apply { maxLines=2; ellipsize=TextUtils.TruncateAt.END }.also { panel.addView(it) }
        candidateView = label("OCR: waiting", 15f).apply { maxLines=2; ellipsize=TextUtils.TruncateAt.END }.also { panel.addView(it) }
        countView = label("${jobs.size} jobs on board", 15f).also { panel.addView(it) }
        recentView = label(recentText(), 15f).apply { setTextColor(Color.rgb(21,110,65)); maxLines=2 }.also { panel.addView(it) }
        panel.addView(row().apply {
            addView(button("Start camera") { startCamera() }, LinearLayout.LayoutParams(0,-2,1f))
            addView(button("Stop") { stopCamera() }, LinearLayout.LayoutParams(0,-2,1f))
        })
        panel.addView(button("Review / add number") {
            val input = EditText(this).apply { setText(candidate ?: ""); inputType = android.text.InputType.TYPE_CLASS_NUMBER }
            val selected = customer; val selectedQueue = queue
            android.app.AlertDialog.Builder(this).setTitle("Confirm job · $selected").setView(input)
                .setPositiveButton("Add") { _, _ -> addJob(input.text.toString().trim(), selected, selectedQueue) }
                .setNegativeButton("Cancel", null).show()
        })
        panel.addView(row().apply {
            addView(button("Choose board photo") { if(!photoBusy) { stopCamera(); photoPicker.launch("image/*") } },LinearLayout.LayoutParams(0,-2,1f))
            addView(button("Review detected cards") { if(!photoBusy) reviewCandidates() },LinearLayout.LayoutParams(0,-2,1f))
        })
        panel.addView(button("Take board photo") { captureBoardPhoto() })
        panel.addView(button("Original photo workflow") { stopCamera(); startActivity(Intent(this, MainActivity::class.java)) })
    }

    private fun clearCandidates() {
        boardCandidates.forEach { it.crop.recycle() }
        boardCandidates=emptyList()
        guideView?.invalidate()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        captureFile?.let { outState.putString("pendingPhoto",it.absolutePath) }
    }
    private fun captureBoardPhoto() {
        if(photoBusy || captureFile!=null) return
        if(ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            permissionForPhoto=true; permission.launch(Manifest.permission.CAMERA); return
        }
        stopCamera()
        try {
            val (file,uri)=com.productionboard.scanner.photo.PhotoStorage.createCameraOutputFile(this)
            captureFile=file
            takePhoto.launch(uri)
        } catch(e:Exception) { captureFile?.delete();captureFile=null;status?.text="Cannot open camera: ${e.message}" }
    }
    private fun scanPhotoFile(file:java.io.File) {
        processPhoto { try { com.productionboard.scanner.processing.ImageLoader.loadUpright(file) } finally {file.delete()} }
    }
    private fun scanPhoto(uri: android.net.Uri) {
        processPhoto {
            val tmp=java.io.File.createTempFile("board-test-", ".img",cacheDir)
            try {
                contentResolver.openInputStream(uri)?.use { input -> tmp.outputStream().use { input.copyTo(it) } } ?: error("Cannot open photo")
                com.productionboard.scanner.processing.ImageLoader.loadUpright(tmp)
            } finally {tmp.delete()}
        }
    }
    private fun processPhoto(load: () -> Bitmap) {
        if(photoBusy) return
        stopCamera(); photoBusy=true; clearCandidates()
        status?.text="Analyzing board photo locally..."
        lifecycleScope.launch {
            val ocr=TesseractOCRProvider(applicationContext)
            try {
                ocr.initialize()
                val bitmap=withContext(Dispatchers.IO) { load() }
                val found=try {BoardFrameScanner(ocr).scan(bitmap)} finally {bitmap.recycle()}
                clearCandidates();boardCandidates=found
                if(page=="Scan") {
                    candidateView?.text="${found.size} magnet candidates"
                    status?.text="Photo processed · review cards"
                    reviewCandidates()
                }
            } catch(e:CancellationException) {throw e}
            catch(e:Exception) {status?.text="Photo scan failed: ${e.message}"}
            finally {ocr.close();photoBusy=false}
        }
    }
    private fun reviewCandidates() {
        stopCamera()
        if(boardCandidates.isEmpty()) {status?.text="No detected cards to review";return}
        val fields=column()
        data class Entry(val number:EditText,val customer:Spinner,val queue:Spinner,val include:CheckBox)
        val entries=mutableListOf<Entry>()
        val ordered=boardCandidates.sortedWith(compareBy<BoardCandidate>{ if(it.box.x+it.box.w/2<.5) 0 else 1 }.thenBy{it.box.y})
        ordered.forEachIndexed { i, item ->
            fields.addView(label("Card ${i+1} · match ${(item.box.score*100).toInt()}%",17f))
            fields.addView(ImageView(this).apply {
                // Independent copy so future scans cannot recycle a displayed bitmap.
                setImageBitmap(item.crop.copy(Bitmap.Config.ARGB_8888,false));scaleType=ImageView.ScaleType.FIT_CENTER
            },LinearLayout.LayoutParams(-1,dp(95)))
            val number=EditText(this).apply {
                hint="Confirm five-digit job number";inputType=android.text.InputType.TYPE_CLASS_NUMBER
                setText(item.number.text.trim().replace(Regex("[ \\t]+"),"").takeIf(::validJobNumber) ?: "")
            }
            fields.addView(label("Raw OCR: ${item.number.text} (${item.number.confidence.toInt()}%) · customer: ${item.customer.text}",13f))
            fields.addView(number)
            val normalized=item.customer.text.uppercase(java.util.Locale.US).replace(Regex("[^A-Z]"),"")
            val guess=customers.firstOrNull { it.uppercase(java.util.Locale.US).replace(Regex("[^A-Z]"),"")==normalized && normalized.isNotEmpty() }
                ?: if(normalized=="MORTENSON") "Mortensen" else "Other / unknown"
            val c=spinner(customers,guess){}
            val q=spinner(listOf("Left","Right"),if(item.box.x+item.box.w/2<.5) "Left" else "Right"){}
            fields.addView(c); fields.addView(q)
            val include=CheckBox(this).apply {text="Verified — include this card";isChecked=false}
            fields.addView(include)
            entries.add(Entry(number,c,q,include))
        }
        val dialog=android.app.AlertDialog.Builder(this).setTitle("Review ${entries.size} detected cards")
            .setView(ScrollView(this).apply{addView(fields)})
            .setPositiveButton("Add verified cards",null).setNegativeButton("Cancel",null).create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val selected=entries.filter{it.include.isChecked}
                val invalid=selected.firstOrNull{!validJobNumber(it.number.text.toString().trim()) || it.customer.selectedItem=="Other / unknown"}
                if(invalid!=null){invalid.number.error="Confirm ID and select a known customer";return@setOnClickListener}
                selected.forEach{addJob(it.number.text.toString().trim(),it.customer.selectedItem.toString(),it.queue.selectedItem.toString())}
                dialog.dismiss();show("Board")
            }
        }
        dialog.show()
    }
    override fun onDestroy() {
        clearCandidates()
        super.onDestroy()
    }

    private fun recentText() = if(recent.isEmpty()) "Last added: —" else "Last added: " + recent.joinToString(" · ")

    private fun addJob(number: String, selected: String, selectedQueue: String): Boolean {
        if (!validJobNumber(number) || selected=="Other / unknown") { status?.text = "Enter five digits and choose a known customer"; return false }
        if (jobs.any { it.number == number }) { status?.text = "$number already on board · no duplicate"; return false }
        jobs.add(LiveJob(number, selected, selectedQueue))
        save()
        status?.text = "Added $number · $selected"
        countView?.text = "${jobs.size} jobs on board"
        recent.addFirst(number)
        while(recent.size>3) recent.removeLast()
        recentView?.text=recentText()
        return true
    }

    private fun save() {
        if (storageOk) prefs.edit().putString("jobs", Json.encodeToString(jobs.toList())).apply()
    }
    private fun board() {
        body.addView(button("Add job manually") { edit(null) })
        val list = column()
        body.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(-1,0,1f))
        for (q in listOf("Left","Right")) {
            val ordered = jobs.filter { it.queue == q }
            list.addView(label("$q queue · ${ordered.size} jobs", 20f))
            list.addView(button("Drop here / move to end of $q") {}.apply {
                setOnDragListener { _, event ->
                    when(event.action) {
                        android.view.DragEvent.ACTION_DRAG_STARTED -> event.localState is String
                        android.view.DragEvent.ACTION_DROP -> { move(event.localState as String, q, null); true }
                        else -> true
                    }
                }
            })
            ordered.forEachIndexed { index, job ->
                val card = column().apply {
                    setPadding(dp(8),dp(8),dp(8),dp(8))
                    setBackgroundColor(0xffe3edf7.toInt())
                    // Cards use the same light surface independent of system night mode.
                    addView(label("#${index+1}   ${job.number}   ${job.customer}", 19f))
                    addView(label("${job.stage} · Team ${job.team.ifBlank { "—" }} · Ship ${job.ship.ifBlank { "—" }} · Days ${job.days.ifBlank { "—" }}", 14f))
                    if(job.notes.isNotBlank()) addView(label(job.notes, 14f))
                    addView(row().apply {
                        addView(button("Edit") { edit(job) })
                        addView(button("↑") { if (index > 0) move(job.number,q,ordered[index-1].number) })
                        addView(button("↓") { if(index < ordered.lastIndex) move(job.number,q,ordered.getOrNull(index+2)?.number) })
                        addView(button("Move queue") { move(job.number, if(q=="Left") "Right" else "Left", null) })
                    })
                    setOnLongClickListener { v ->
                        v.startDragAndDrop(android.content.ClipData.newPlainText("job",job.number), View.DragShadowBuilder(v),job.number,0)
                    }
                    setOnDragListener { _, event ->
                        when(event.action) {
                            android.view.DragEvent.ACTION_DRAG_STARTED -> event.localState is String
                            android.view.DragEvent.ACTION_DROP -> { move(event.localState as String,q,job.number); true }
                            else -> true
                        }
                    }
                }
                list.addView(card, LinearLayout.LayoutParams(-1,-2).apply { bottomMargin=dp(5) })
            }
        }
        body.addView(button("Generate status email") { email() })
    }

    private fun move(number: String, targetQueue: String, before: String?) {
        if(number == before) return
        val old = jobs.firstOrNull { it.number == number } ?: return
        jobs.remove(old)
        val at = jobs.indexOfFirst { it.number == before }
        if(at < 0) jobs.add(old.copy(queue=targetQueue)) else jobs.add(at,old.copy(queue=targetQueue))
        save(); show("Board")
    }
    private fun edit(job: LiveJob?) {
        val fields = column()
        fun field(hint: String, value: String) = EditText(this).apply { this.hint=hint; setText(value); fields.addView(this) }
        val number = field("Five-digit project number",job?.number ?: "")
        number.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        var c = job?.customer ?: customer
        var q = job?.queue ?: queue
        var s = job?.stage ?: "Unknown"
        fields.addView(spinner(customers,c){c=it})
        fields.addView(spinner(listOf("Left","Right"),q){q=it})
        fields.addView(spinner(stages,s){s=it})
        val team = field("Team",job?.team ?: "")
        val ship = field("Ship date YYYY-MM-DD",job?.ship ?: "")
        val days = field("Estimated days remaining",job?.days ?: "")
        val notes = field("Notes / open items",job?.notes ?: "")
        val dialog = android.app.AlertDialog.Builder(this).setTitle("Edit project").setView(ScrollView(this).apply { addView(fields) })
            .setPositiveButton("Save", null).setNegativeButton("Cancel",null).apply {
                if(job!=null) setNeutralButton("Delete") { _,_ ->
                    android.app.AlertDialog.Builder(this@LiveBoardActivity).setMessage("Remove ${job.number}?")
                        .setPositiveButton("Remove"){_,_->jobs.remove(job);save();show("Board")}.setNegativeButton("Cancel",null).show()
                }
            }.create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val n = number.text.toString().trim()
                if(!validJobNumber(n) || jobs.any { it.number==n && it.number!=job?.number }) { number.error="Unique five-digit number required";return@setOnClickListener }
                val date = ship.text.toString().trim()
                if(date.isNotEmpty() && runCatching { LocalDate.parse(date) }.isFailure) { ship.error="Use YYYY-MM-DD";return@setOnClickListener }
                val d = days.text.toString().trim()
                if(d.isNotEmpty() && (d.toIntOrNull() ?: -1)<0) { days.error="Enter nonnegative days or leave blank";return@setOnClickListener }
                val updated=LiveJob(n,c,q,s,team.text.toString().trim(),date,d,notes.text.toString())
                val i=job?.let { jobs.indexOf(it) } ?: -1
                if(i>=0) jobs[i]=updated else jobs.add(updated)
                save();dialog.dismiss();show("Board")
            }
        }
        dialog.show()
    }
    private fun analytics() {
        val list=column()
        body.addView(ScrollView(this).apply{addView(list)},LinearLayout.LayoutParams(-1,0,1f))
        val active=jobs.filter{it.stage!="Complete"}
        list.addView(label("Analytics dashboard",24f))
        list.addView(label("Active: ${active.size}   Complete: ${jobs.size-active.size}",20f))
        val today=LocalDate.now()
        val dates=active.mapNotNull{runCatching{LocalDate.parse(it.ship)}.getOrNull()}
        list.addView(label("Past ship date: ${dates.count{it.isBefore(today)}} · Unknown dates: ${active.size-dates.size}",17f))
        list.addView(label("Estimated days: ${active.sumOf{it.days.toIntOrNull() ?: 0}} (reported on ${active.count{it.days.toIntOrNull()!=null}} jobs)",17f))
        fun bars(title:String, keys:List<String>, count:(String)->Int) {
            list.addView(label(title,20f))
            keys.forEach { key ->
                val n=count(key)
                list.addView(label("$key · $n",15f))
                list.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max=active.size.coerceAtLeast(1);progress=n })
            }
        }
        bars("By customer",customers){k->active.count{it.customer==k}}
        bars("By stage",stages.filter{it!="Complete"}){k->active.count{it.stage==k}}
        bars("By queue",listOf("Left","Right")){k->active.count{it.queue==k}}
        list.addView(label("Snapshot only — no historical throughput inferred.",14f))
        body.addView(button("Generate status email"){email()})
    }
    private fun email() {
        fun field(value:String)=FieldResult(value,value,100f,true,"manual")
        val ordered=listOf("Left","Right").flatMap{q->jobs.filter{it.queue==q}}
        val rows=ordered.mapIndexed{i,j->ReviewRow(id=j.number,rowIndex=i,projectNumber=field(j.number),
            customer=field(j.customer),daysRemaining=field(if(j.stage=="Complete") "Complete" else j.days.ifBlank{"Unknown"}),needsReview=false)}
        val generated=EmailGenerator.generate(rows)
        android.app.AlertDialog.Builder(this).setTitle(generated.subject).setMessage(generated.body)
            .setPositiveButton("Share draft"){_,_->
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                    type="text/plain";putExtra(Intent.EXTRA_SUBJECT,generated.subject);putExtra(Intent.EXTRA_TEXT,generated.body)
                },"Share status report"))
            }.setNegativeButton("Close",null).show()
    }
    private fun dp(n:Int)=(n*resources.displayMetrics.density).toInt()
    private fun column()=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
    private fun row()=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL}
    private fun label(s:String,size:Float)=TextView(this).apply{text=s;textSize=size;setTextColor(Color.rgb(22,42,63));setPadding(0,dp(4),0,dp(4))}
    private fun button(s:String,action:()->Unit)=Button(lightContext).apply{text=s;isAllCaps=false;setOnClickListener{action()}}
}
