package com.boasnotas.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.exifinterface.media.ExifInterface
import com.boasnotas.R
import com.boasnotas.data.AppSettings
import com.boasnotas.data.HandwritingIndex
import com.boasnotas.data.NotebookMeta
import com.boasnotas.data.NotebookStore
import com.boasnotas.data.SyncWorker
import com.boasnotas.model.History
import com.boasnotas.model.Notebook
import com.boasnotas.model.PaperTemplate
import com.boasnotas.model.TextBox
import com.boasnotas.render.PageWorker
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.io.FileOutputStream
import kotlin.math.roundToInt

/**
 * A tela do caderno. Vários cadernos podem ficar abertos em abas (no topo); trocar de aba
 * salva o caderno atual e abre o outro na mesma folha de desenho.
 */
class EditorActivity : AppCompatActivity(), NoteCanvasView.Listener {

    private lateinit var store: NotebookStore
    private lateinit var settings: AppSettings
    private lateinit var notebook: Notebook
    private var worker: PageWorker? = null
    private lateinit var canvas: NoteCanvasView

    private lateinit var btnUndo: ImageButton
    private lateinit var btnRedo: ImageButton
    private lateinit var pageIndicator: TextView
    private lateinit var titleView: TextView
    private lateinit var colorRow: LinearLayout
    private lateinit var sizeRow: LinearLayout
    private lateinit var sizeDivider: View
    private lateinit var toolHint: TextView
    private lateinit var selectionBar: View
    private lateinit var tabRow: LinearLayout
    private lateinit var btnShapes: ImageButton
    private lateinit var toolButtons: Map<ToolKind, ImageButton>

    private val io = NotebookStore.io
    private val handler = Handler(Looper.getMainLooper())
    private var dirty = false
    private var needsSync = false
    private val saveRunnable = Runnable { save() }

    // ---- Abas ----
    private var tabs = mutableListOf<String>()
    private val tabTitles = HashMap<String, String>()
    private val histories = HashMap<String, History>()

    // ---- Ferramentas: cores e espessuras de cada uma (o usuário pode trocar) ----
    private lateinit var penColors: IntArray
    private lateinit var hlColors: IntArray
    private lateinit var penWidths: FloatArray
    private lateinit var hlWidths: FloatArray
    private lateinit var eraserSizes: FloatArray
    private var penColorIdx = 0
    private var penSizeIdx = 1
    private var hlColorIdx = 0
    private var hlSizeIdx = 1
    private var eraserSizeIdx = 1
    private var textSizeIdx = 1
    private var popup: PopupWindow? = null

    private val saveAsPdf = registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        if (uri == null) return@registerForActivityResult
        exportTo { file ->
            try {
                contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                Toast.makeText(this, "PDF salvo", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Não foi possível salvar: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private val pickImage = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) insertImage(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_editor)
        findViewById<View>(R.id.root).applySystemBarPadding()

        store = NotebookStore(this)
        settings = AppSettings(this)

        canvas = findViewById(R.id.canvas)
        btnUndo = findViewById(R.id.btnUndo)
        btnRedo = findViewById(R.id.btnRedo)
        pageIndicator = findViewById(R.id.pageIndicator)
        titleView = findViewById(R.id.title)
        colorRow = findViewById(R.id.colorRow)
        sizeRow = findViewById(R.id.sizeRow)
        sizeDivider = findViewById(R.id.sizeDivider)
        toolHint = findViewById(R.id.toolHint)
        selectionBar = findViewById(R.id.selectionBar)
        tabRow = findViewById(R.id.tabRow)
        btnShapes = findViewById(R.id.btnShapes)

        toolButtons = mapOf(
            ToolKind.PEN to findViewById<ImageButton>(R.id.toolPen),
            ToolKind.HIGHLIGHTER to findViewById<ImageButton>(R.id.toolHighlighter),
            ToolKind.ERASER to findViewById<ImageButton>(R.id.toolEraser),
            ToolKind.LASSO to findViewById<ImageButton>(R.id.toolLasso),
            ToolKind.LASER to findViewById<ImageButton>(R.id.toolLaser),
            ToolKind.TEXT to findViewById<ImageButton>(R.id.toolText),
        )
        toolButtons.forEach { (kind, btn) ->
            btn.setOnClickListener {
                // tocar de novo na ferramenta já escolhida abre as opções dela
                if (canvas.tool == kind) toolOptions(kind, btn) else selectTool(kind)
            }
        }
        findViewById<View>(R.id.btnImage).setOnClickListener {
            pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        btnShapes.setOnClickListener {
            canvas.shapeMode = !canvas.shapeMode
            settings.putInt("shapeMode", if (canvas.shapeMode) 1 else 0)
            refreshToolbar()
            Toast.makeText(
                this,
                if (canvas.shapeMode) "Formas automáticas ligadas: cada traço vira forma perfeita"
                else "Formas automáticas desligadas (segurar a caneta parada no fim ainda funciona)",
                Toast.LENGTH_SHORT,
            ).show()
        }

        loadToolSettings()
        canvas.shapeMode = settings.getInt("shapeMode", 0) == 1
        canvas.listener = this

        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnNewTab).setOnClickListener { pickNotebookForTab() }
        btnUndo.setOnClickListener { canvas.undo() }
        btnRedo.setOnClickListener { canvas.redo() }
        pageIndicator.setOnClickListener { showPages() }
        findViewById<View>(R.id.btnAddPage).setOnClickListener {
            val at = canvas.addPageLikeCurrent()
            Toast.makeText(this, "Página ${at + 1} adicionada", Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.btnMenu).setOnClickListener { showMenu(it) }

        findViewById<View>(R.id.selDelete).setOnClickListener { canvas.deleteSelection() }
        findViewById<View>(R.id.selDuplicate).setOnClickListener { canvas.duplicateSelection() }
        findViewById<View>(R.id.selCopy).setOnClickListener {
            if (canvas.copySelection()) {
                Toast.makeText(this, "Copiado. Com o laço, toque num lugar vazio da página para colar.", Toast.LENGTH_LONG).show()
            }
        }
        findViewById<View>(R.id.selCut).setOnClickListener {
            canvas.cutSelection()
            Toast.makeText(this, "Recortado. Com o laço, toque num lugar vazio para colar.", Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.selColor).setOnClickListener { pickSelectionColor(it) }
        findViewById<View>(R.id.selDone).setOnClickListener { canvas.clearSelection() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (canvas.hasSelection) canvas.clearSelection() else finish()
            }
        })

        // Abas abertas da última vez + o caderno pedido agora
        tabs = settings.openTabs.filter { store.exists(it) }.distinct().toMutableList()
        val requested = intent.getStringExtra(EXTRA_ID)
        if (requested != null && store.exists(requested) && requested !in tabs) tabs.add(requested)
        val first = requested?.takeIf { it in tabs } ?: tabs.lastOrNull()
        if (first == null) {
            Toast.makeText(this, "Não foi possível abrir o caderno", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        settings.openTabs = tabs
        val page = intent.getIntExtra(EXTRA_PAGE, -1)
        if (!openNotebook(first, page)) return

        val lastTool = ToolKind.entries.getOrElse(settings.getInt("tool", 0)) { ToolKind.PEN }
        selectTool(if (lastTool == ToolKind.LASSO) ToolKind.PEN else lastTool)
    }

    // ---------------- Abas ----------------

    /** Abre (ou troca para) o caderno [id]. Devolve false se não deu para abrir. */
    private fun openNotebook(id: String, page: Int = -1): Boolean {
        if (::notebook.isInitialized && notebook.id == id) {
            if (page >= 0) canvas.scrollToPage(page)
            return true
        }
        val nb = try {
            store.load(id)
        } catch (e: Exception) {
            Toast.makeText(this, "Não foi possível abrir o caderno", Toast.LENGTH_LONG).show()
            tabs.remove(id)
            settings.openTabs = tabs
            if (::notebook.isInitialized) {
                refreshTabs()
                return false
            }
            val other = tabs.lastOrNull()
            if (other != null) return openNotebook(other)
            finish()
            return false
        }
        if (::notebook.isInitialized) leaveCurrent()
        notebook = nb
        tabTitles[id] = nb.title
        worker = PageWorker(if (nb.hasPdf) store.pdfFile(nb.id) else null, store.assetsDir(nb.id))
        val startPage = if (page >= 0) page else getPreferences(Context.MODE_PRIVATE).getInt("page_$id", 0)
        canvas.setup(nb, worker, settings, startPage, store.assetsDir(nb.id), histories.getOrPut(id) { History() })
        titleView.text = nb.title
        selectionBar.visibility = View.GONE
        dirty = false
        needsSync = false
        refreshTabs()
        onHistoryChanged()
        return true
    }

    /** Salva o caderno atual antes de trocar de aba. */
    private fun leaveCurrent() {
        getPreferences(Context.MODE_PRIVATE).edit().putInt("page_${notebook.id}", canvas.currentPageIndex).apply()
        save()
        scheduleIndexAndSync()
        cleanUnusedImages()
        worker?.close()
        worker = null
    }

    private fun refreshTabs() {
        tabRow.removeAllViews()
        tabs.forEach { id ->
            val title = tabTitles[id] ?: store.list().firstOrNull { it.id == id }?.title?.also { tabTitles[id] = it } ?: "Caderno"
            val tab = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.tab_bg)
                isSelected = ::notebook.isInitialized && notebook.id == id
                setPadding(dpi(14), 0, dpi(4), 0)
            }
            tab.addView(TextView(this).apply {
                text = title
                textSize = 14f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = dpi(200)
                setTextColor(getColor(if (tab.isSelected) R.color.text else R.color.textSecondary))
            })
            tab.addView(ImageButton(this).apply {
                setImageResource(R.drawable.ic_close)
                setBackgroundResource(android.R.color.transparent)
                imageTintList = getColorStateList(R.color.textSecondary)
                contentDescription = "Fechar aba"
                setOnClickListener { closeTab(id) }
            }, LinearLayout.LayoutParams(dpi(32), dpi(32)))
            tab.setOnClickListener { if (notebook.id != id) openNotebook(id) }
            tabRow.addView(tab, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dpi(36)).apply {
                marginEnd = dpi(4)
            })
        }
    }

    /** O "+" das abas: escolher outro caderno para abrir numa aba nova (sem sair deste). */
    private fun pickNotebookForTab() {
        val all = store.list()
        if (all.isEmpty()) return
        val names = all.map { (if (it.id in tabs) "✓ " else "") + it.title }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Abrir caderno em nova aba")
            .setItems(names) { _, which ->
                val id = all[which].id
                if (id !in tabs) {
                    tabs.add(id)
                    settings.openTabs = tabs
                }
                openNotebook(id)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun closeTab(id: String) {
        val idx = tabs.indexOf(id)
        if (idx < 0) return
        if (::notebook.isInitialized && notebook.id == id) {
            val next = tabs.getOrNull(idx + 1) ?: tabs.getOrNull(idx - 1)
            tabs.removeAt(idx)
            settings.openTabs = tabs
            histories.remove(id)
            if (next == null) {
                finish()
                return
            }
            openNotebook(next)
        } else {
            tabs.removeAt(idx)
            settings.openTabs = tabs
            histories.remove(id)
            refreshTabs()
        }
    }

    // ---------------- Ferramentas ----------------

    private fun loadToolSettings() {
        fun ints(key: String, def: IntArray) = settings.getString(key)?.split(',')?.mapNotNull { it.toLongOrNull()?.toInt() }
            ?.takeIf { it.size == def.size }?.toIntArray() ?: def.copyOf()
        fun floats(key: String, def: FloatArray) = settings.getString(key)?.split(',')?.mapNotNull { it.toFloatOrNull() }
            ?.takeIf { it.size == def.size }?.toFloatArray() ?: def.copyOf()
        penColors = ints("penColors", Palette.penSlots)
        hlColors = ints("hlColors", Palette.highlighterSlots)
        penWidths = floats("penWidths", Palette.penWidths)
        hlWidths = floats("hlWidths", Palette.highlighterWidths)
        eraserSizes = floats("eraserSizes", Palette.eraserRadii)
        penColorIdx = settings.getInt("penColor", 0).coerceIn(0, penColors.size - 1)
        penSizeIdx = settings.getInt("penSize", 1).coerceIn(0, 2)
        hlColorIdx = settings.getInt("hlColor", 0).coerceIn(0, hlColors.size - 1)
        hlSizeIdx = settings.getInt("hlSize", 1).coerceIn(0, 2)
        eraserSizeIdx = settings.getInt("eraserSize", 1).coerceIn(0, 2)
        textSizeIdx = settings.getInt("textSize", 1).coerceIn(0, 2)
        applyToolSettings()
    }

    private fun saveToolSettings() {
        settings.putString("penColors", penColors.joinToString(",") { (it.toLong() and 0xFFFFFFFFL).toString() })
        settings.putString("hlColors", hlColors.joinToString(",") { (it.toLong() and 0xFFFFFFFFL).toString() })
        settings.putString("penWidths", penWidths.joinToString(","))
        settings.putString("hlWidths", hlWidths.joinToString(","))
        settings.putString("eraserSizes", eraserSizes.joinToString(","))
        settings.putInt("penColor", penColorIdx)
        settings.putInt("penSize", penSizeIdx)
        settings.putInt("hlColor", hlColorIdx)
        settings.putInt("hlSize", hlSizeIdx)
        settings.putInt("eraserSize", eraserSizeIdx)
        settings.putInt("textSize", textSizeIdx)
    }

    private fun applyToolSettings() {
        canvas.penColor = penColors[penColorIdx]
        canvas.penWidth = penWidths[penSizeIdx]
        canvas.highlighterColor = hlColors[hlColorIdx]
        canvas.highlighterWidth = hlWidths[hlSizeIdx]
        canvas.eraserRadius = eraserSizes[eraserSizeIdx]
    }

    private fun selectTool(kind: ToolKind) {
        canvas.tool = kind
        if (kind != ToolKind.LASSO) settings.putInt("tool", kind.ordinal)
        refreshToolbar()
    }

    private fun refreshToolbar() {
        val shown = if (canvas.isPenButtonHeld) ToolKind.ERASER else canvas.tool
        toolButtons.forEach { (k, b) -> b.isSelected = k == shown }
        colorRow.removeAllViews()
        sizeRow.removeAllViews()
        toolHint.text = ""
        when (shown) {
            ToolKind.PEN -> {
                addColors(penColors, penColorIdx, withOpacity = true) { penColorIdx = it }
                addSizes(penSizeIdx, penColors[penColorIdx]) { penSizeIdx = it }
            }
            ToolKind.HIGHLIGHTER -> {
                addColors(hlColors, hlColorIdx, withOpacity = false) { hlColorIdx = it }
                addSizes(hlSizeIdx, hlColors[hlColorIdx]) { hlSizeIdx = it }
            }
            ToolKind.ERASER -> {
                addSizes(eraserSizeIdx, 0xFF9AA0A6.toInt()) { eraserSizeIdx = it }
                toolHint.text = (if (settings.eraseWholeStroke) "Apaga o traço inteiro" else "Apaga só onde passa") +
                    (if (settings.eraseHighlighterOnly) " · só marca-texto" else "") + "  (toque de novo na borracha para opções)"
            }
            ToolKind.LASSO -> toolHint.text = "Circule ou toque no que quer selecionar. Arraste para mover; a bolinha do canto aumenta/diminui"
            ToolKind.LASER -> toolHint.text = "Aponte com a caneta: o rastro brilha e some sozinho (não fica salvo)"
            ToolKind.TEXT -> {
                addColors(penColors, penColorIdx, withOpacity = false) { penColorIdx = it }
                addSizes(textSizeIdx, penColors[penColorIdx]) { textSizeIdx = it }
                toolHint.text = "Toque na página para escrever (ou num texto para editar)"
            }
        }
        btnShapes.visibility = if (shown == ToolKind.PEN || shown == ToolKind.HIGHLIGHTER) View.VISIBLE else View.GONE
        btnShapes.isSelected = canvas.shapeMode
        val hasColors = colorRow.childCount > 0
        colorRow.visibility = if (hasColors) View.VISIBLE else View.GONE
        sizeDivider.visibility = if (hasColors) View.VISIBLE else View.GONE
        sizeRow.visibility = if (sizeRow.childCount > 0) View.VISIBLE else View.GONE
    }

    /**
     * As bolinhas de cor da ferramenta. Tocar numa bolinha que já está escolhida abre a paleta
     * completa, e a cor escolhida lá passa a ocupar essa bolinha.
     */
    private fun addColors(colors: IntArray, selected: Int, withOpacity: Boolean, onPick: (Int) -> Unit) {
        colors.forEachIndexed { i, c ->
            val v = SwatchView(this, c)
            v.isSelected = i == selected
            v.setOnClickListener {
                if (i == selected) {
                    showPalette(v, c, withOpacity) { newColor ->
                        colors[i] = newColor
                        applyToolSettings()
                        saveToolSettings()
                    }
                } else {
                    onPick(i)
                    applyToolSettings()
                    saveToolSettings()
                    refreshToolbar()
                }
            }
            colorRow.addView(v)
        }
    }

    private fun addSizes(selected: Int, color: Int, onPick: (Int) -> Unit) {
        for (i in 0..2) {
            val v = SizeView(this, i)
            v.dotColor = color or (0xFF shl 24)
            v.isSelected = i == selected
            v.setOnClickListener {
                if (i == selected) {
                    toolOptions(canvas.tool, v)
                } else {
                    onPick(i)
                    applyToolSettings()
                    saveToolSettings()
                    refreshToolbar()
                }
            }
            sizeRow.addView(v)
        }
    }

    private fun recentColors(): MutableList<Int> =
        settings.getString("recentColors")?.split(',')?.mapNotNull { it.toLongOrNull()?.toInt() }?.toMutableList()
            ?: mutableListOf()

    private fun rememberColor(c: Int) {
        val list = recentColors()
        val opaque = c or (0xFF shl 24)
        list.removeAll { (it or (0xFF shl 24)) == opaque }
        list.add(0, opaque)
        settings.putString("recentColors", list.take(9).joinToString(",") { (it.toLong() and 0xFFFFFFFFL).toString() })
    }

    private fun showPalette(anchor: View, current: Int, withOpacity: Boolean, onPick: (Int) -> Unit) {
        popup?.dismiss()
        var last = current
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(Popovers.title(this, "Cor"))
        content.addView(Popovers.colorPalette(this, current, recentColors(), withOpacity) { c ->
            last = c
            onPick(c)
        })
        popup = Popovers.show(anchor, content).apply {
            setOnDismissListener {
                if (last != current) rememberColor(last)
                refreshToolbar()
            }
        }
    }

    /** Opções da ferramenta (tocar de novo nela, ou na espessura já escolhida). */
    private fun toolOptions(kind: ToolKind, anchor: View) {
        popup?.dismiss()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        when (kind) {
            ToolKind.PEN -> {
                box.addView(Popovers.title(this, "Caneta"))
                box.addView(
                    Popovers.choice(
                        this,
                        listOf("Tinteiro" to "varia com a pressão", "Esferográfica" to "traço sempre igual"),
                        if (settings.pressureEnabled) 0 else 1,
                    ) { settings.pressureEnabled = it == 0 },
                )
                box.addView(Popovers.label(this, "Espessura"))
                box.addView(
                    Popovers.slider(this, 0.4f, 12f, 0.1f, penWidths[penSizeIdx], { "%.1f pt".format(it) }) { v ->
                        penWidths[penSizeIdx] = v
                        applyToolSettings()
                        saveToolSettings()
                    },
                )
            }
            ToolKind.HIGHLIGHTER -> {
                box.addView(Popovers.title(this, "Marca-texto"))
                box.addView(Popovers.label(this, "Espessura"))
                box.addView(
                    Popovers.slider(this, 3f, 40f, 1f, hlWidths[hlSizeIdx], { "${it.roundToInt()} pt" }) { v ->
                        hlWidths[hlSizeIdx] = v
                        applyToolSettings()
                        saveToolSettings()
                    },
                )
            }
            ToolKind.ERASER -> {
                box.addView(Popovers.title(this, "Borracha"))
                box.addView(
                    Popovers.choice(
                        this,
                        listOf("Apagador de pixel" to "apaga só onde passa", "Apagador de objetos" to "apaga o traço inteiro"),
                        if (settings.eraseWholeStroke) 1 else 0,
                    ) { settings.eraseWholeStroke = it == 1 },
                )
                box.addView(Popovers.label(this, "Tamanho"))
                box.addView(
                    Popovers.slider(this, 1f, 40f, 0.5f, eraserSizes[eraserSizeIdx], { "%.1f pt".format(it) }) { v ->
                        eraserSizes[eraserSizeIdx] = v
                        applyToolSettings()
                        saveToolSettings()
                    },
                )
                box.addView(Popovers.switch(this, "Apagar apenas marca-texto", settings.eraseHighlighterOnly) {
                    settings.eraseHighlighterOnly = it
                })
            }
            else -> return
        }
        popup = Popovers.show(anchor, box).apply { setOnDismissListener { refreshToolbar() } }
    }

    private fun pickSelectionColor(anchor: View) {
        showPalette(anchor, penColors[penColorIdx], withOpacity = false) { c ->
            canvas.recolorSelection(c or (0xFF shl 24))
        }
    }

    // ---------------- Avisos da folha ----------------

    override fun onCurrentPageChanged(index: Int, count: Int) {
        pageIndicator.text = "${index + 1} / $count"
    }

    override fun onNotebookEdited() {
        dirty = true
        needsSync = true
        notebook.modified = System.currentTimeMillis()
        handler.removeCallbacks(saveRunnable)
        handler.postDelayed(saveRunnable, 1500)
    }

    override fun onHistoryChanged() {
        btnUndo.isEnabled = canvas.history.canUndo
        btnUndo.alpha = if (canvas.history.canUndo) 1f else 0.35f
        btnRedo.isEnabled = canvas.history.canRedo
        btnRedo.alpha = if (canvas.history.canRedo) 1f else 0.35f
        onCurrentPageChanged(canvas.currentPageIndex, canvas.pageCount)
    }

    override fun onToolChangedByPen(tool: ToolKind) = refreshToolbar()

    override fun onPasteRequest(pageIndex: Int, x: Float, y: Float, sx: Float, sy: Float) {
        popup?.dismiss()
        val btn = com.google.android.material.button.MaterialButton(this).apply {
            text = "Colar"
            setOnClickListener {
                popup?.dismiss()
                canvas.pasteAt(pageIndex, x, y)
                refreshToolbar()
            }
        }
        val pw = PopupWindow(btn, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true)
        pw.isOutsideTouchable = true
        pw.elevation = dp(6f)
        val loc = IntArray(2)
        canvas.getLocationOnScreen(loc)
        pw.showAtLocation(canvas, Gravity.NO_GRAVITY, loc[0] + sx.toInt() - dpi(40), loc[1] + sy.toInt() - dpi(64))
        popup = pw
    }

    override fun onPageAdded(index: Int) {
        Toast.makeText(this, "Página ${index + 1} adicionada", Toast.LENGTH_SHORT).show()
    }

    override fun onPenButtonHold(held: Boolean) = refreshToolbar()

    override fun onTextRequest(pageIndex: Int, x: Float, y: Float, existing: TextBox?) {
        val page = notebook.pages.getOrNull(pageIndex) ?: return
        val input = EditText(this).apply {
            setText(existing?.text ?: "")
            hint = "Digite aqui"
            minLines = 3
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setSelection(text.length)
        }
        val frame = LinearLayout(this).apply {
            setPadding(dpi(22), dpi(8), dpi(22), 0)
            addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val b = MaterialAlertDialogBuilder(this)
            .setTitle(if (existing == null) "Novo texto" else "Editar texto")
            .setView(frame)
            .setPositiveButton("OK") { _, _ ->
                val text = input.text.toString().trimEnd()
                if (text.isBlank()) {
                    if (existing != null) canvas.putText(pageIndex, existing, null)
                    return@setPositiveButton
                }
                val box = existing?.copy(text = text) ?: run {
                    val left = x.coerceAtMost(page.width - 150f).coerceAtLeast(10f)
                    val size = Palette.textSizes[textSizeIdx]
                    TextBox(
                        NotebookStore.newId(), left, (y - size * 0.6f).coerceAtLeast(0f),
                        (page.width - left - 30f).coerceAtLeast(120f), text, size, (penColors[penColorIdx] or (0xFF shl 24)),
                    )
                }
                canvas.putText(pageIndex, existing, box)
            }
            .setNegativeButton("Cancelar", null)
        if (existing != null) b.setNeutralButton("Apagar") { _, _ -> canvas.putText(pageIndex, existing, null) }
        val dialog = b.show()
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        input.requestFocus()
    }

    /** Copia a foto para dentro do caderno (reduzida e na posição certa) e cola na página. */
    private fun insertImage(uri: Uri) {
        val dir = store.assetsDir(notebook.id)
        val isPng = contentResolver.getType(uri) == "image/png"
        io.execute {
            val result = runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 2048) sample *= 2
                var bmp = contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
                } ?: throw IllegalStateException("Imagem não reconhecida")
                val rotation = contentResolver.openInputStream(uri)?.use {
                    ExifInterface(it).rotationDegrees
                } ?: 0
                if (rotation != 0) {
                    val m = Matrix().apply { postRotate(rotation.toFloat()) }
                    bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                }
                dir.mkdirs()
                val name = NotebookStore.newId() + if (isPng) ".png" else ".jpg"
                FileOutputStream(File(dir, name)).use {
                    bmp.compress(if (isPng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 90, it)
                }
                Triple(name, bmp.width, bmp.height)
            }
            runOnUiThread {
                result.onSuccess { (name, w, h) ->
                    canvas.insertImage(name, w, h)
                    refreshToolbar()
                }
                result.onFailure { Toast.makeText(this, "Não foi possível colar a imagem: ${it.message}", Toast.LENGTH_LONG).show() }
            }
        }
    }

    override fun onSelectionChanged(hasSelection: Boolean) {
        selectionBar.visibility = if (hasSelection) View.VISIBLE else View.GONE
    }

    // ---------------- Menu e páginas ----------------

    private fun showMenu(anchor: View) {
        val page = canvas.currentPageIndex
        val isPdfPage = notebook.pages.getOrNull(page)?.isPdf == true
        val popupMenu = PopupMenu(this, anchor)
        val m = popupMenu.menu
        m.add(0, 1, 0, "Nova página depois desta (escolher papel)…")
        m.add(0, 2, 0, "Duplicar esta página")
        if (!isPdfPage) m.add(0, 3, 0, "Mudar o papel desta página…")
        m.add(0, 4, 0, "Apagar esta página")
        m.add(0, 5, 0, "Exportar / compartilhar PDF")
        m.add(0, 6, 0, "Salvar PDF no tablet…")
        m.add(0, 7, 0, "Configurações")
        popupMenu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> askTemplate("Papel da nova página") { canvas.addPage(page, it) }
                2 -> canvas.duplicatePage(page)
                3 -> askTemplate("Papel desta página") { canvas.setTemplate(page, it) }
                4 -> confirmDeletePage(page)
                5 -> exportTo { shareFile(it) }
                6 -> saveAsPdf.launch(safeFileName() + ".pdf")
                7 -> SettingsDialog.show(this, settings) {
                    canvas.setHorizontal(settings.horizontalPages)
                    refreshToolbar()
                }
            }
            true
        }
        popupMenu.show()
    }

    private fun askTemplate(title: String, onPick: (PaperTemplate) -> Unit) {
        val items = PaperTemplate.entries.map { it.label }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setItems(items) { _, which ->
                val t = PaperTemplate.entries[which]
                notebook.defaultTemplate = t
                onPick(t)
            }
            .show()
    }

    private fun confirmDeletePage(index: Int) {
        if (canvas.pageCount <= 1) {
            Toast.makeText(this, "O caderno precisa ter pelo menos uma página", Toast.LENGTH_SHORT).show()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Apagar a página ${index + 1}?")
            .setMessage("Você pode desfazer logo em seguida, se mudar de ideia.")
            .setPositiveButton("Apagar") { _, _ -> canvas.deletePage(index) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showPages() {
        val w = worker ?: return
        PagesDialog.show(this, notebook.pages, canvas.currentPageIndex, w,
            onOpen = { canvas.scrollToPage(it) },
            onAdd = { canvas.addPage(notebook.pages.size - 1, notebook.defaultTemplate) },
        )
    }

    // ---------------- Exportar ----------------

    private fun safeFileName() =
        notebook.title.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifEmpty { "Caderno" }

    private fun exportTo(onDone: (File) -> Unit) {
        val w = worker ?: return
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Gerando PDF…")
            .setMessage("${notebook.pages.size} página(s)")
            .setCancelable(false)
            .show()
        val dir = File(cacheDir, "exports").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, safeFileName() + ".pdf")
        w.exportPdf(notebook.pages, file) { error ->
            dialog.dismiss()
            if (error != null) {
                Toast.makeText(this, "Erro ao gerar o PDF: ${error.message}", Toast.LENGTH_LONG).show()
            } else {
                onDone(file)
            }
        }
    }

    private fun shareFile(file: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, notebook.title)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, "Compartilhar PDF"))
    }

    // ---------------- Salvar ----------------

    private fun save() {
        handler.removeCallbacks(saveRunnable)
        if (!::notebook.isInitialized || !dirty) return
        dirty = false
        val meta = NotebookMeta.of(notebook)
        val pages = notebook.pages.map { it.snapshot() }
        io.execute {
            try {
                store.save(meta, pages)
                NotebookStore.notifyChanged()
            } catch (e: Exception) {
                handler.post { Toast.makeText(this, "Erro ao salvar: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }
    }

    /** Depois que o salvamento acabar (a fila é a mesma): busca na letra e Google Drive. */
    private fun scheduleIndexAndSync() {
        if (!::notebook.isInitialized || !needsSync) return
        needsSync = false
        val id = notebook.id
        val app = applicationContext
        io.execute {
            HandwritingIndex.requestIndex(app, id)
            SyncWorker.schedule(app, id)
        }
    }

    /** Apaga imagens do caderno atual que não estão mais em nenhuma página. */
    private fun cleanUnusedImages() {
        if (!::notebook.isInitialized) return
        val used = canvas.usedImageFiles()
        val dir = store.assetsDir(notebook.id)
        io.execute { dir.listFiles()?.filter { it.name !in used }?.forEach { it.delete() } }
    }

    override fun onPause() {
        super.onPause()
        popup?.dismiss()
        if (!::notebook.isInitialized) return
        getPreferences(Context.MODE_PRIVATE).edit().putInt("page_${notebook.id}", canvas.currentPageIndex).apply()
        save()
        scheduleIndexAndSync()
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(saveRunnable)
        worker?.close()
        if (isFinishing) cleanUnusedImages()
    }

    companion object {
        const val EXTRA_ID = "notebook_id"
        const val EXTRA_PAGE = "page"

        fun open(context: Context, id: String, page: Int = -1) {
            context.startActivity(
                Intent(context, EditorActivity::class.java).putExtra(EXTRA_ID, id).putExtra(EXTRA_PAGE, page),
            )
        }
    }
}
