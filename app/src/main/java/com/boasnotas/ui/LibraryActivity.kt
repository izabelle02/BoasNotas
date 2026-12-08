package com.boasnotas.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.boasnotas.BoasNotasApp
import com.boasnotas.R
import com.boasnotas.data.AppSettings
import com.boasnotas.data.DriveSync
import com.boasnotas.data.FolderInfo
import com.boasnotas.data.HandwritingIndex
import com.boasnotas.data.NotebookInfo
import com.boasnotas.data.NotebookStore
import com.boasnotas.data.SyncWorker
import com.boasnotas.model.PaperTemplate
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlin.math.max

/** Tela inicial: a estante de cadernos. */
class LibraryActivity : AppCompatActivity() {

    private lateinit var store: NotebookStore
    private lateinit var listView: RecyclerView
    private lateinit var empty: View
    private val adapter = NotebookAdapter()
    private var items: List<NotebookInfo> = emptyList()
    private var folders: List<FolderInfo> = emptyList()

    /** O que aparece na grade: pastas primeiro, depois cadernos. */
    private sealed class Entry {
        class Folder(val folder: FolderInfo, val count: Int) : Entry()
        class Book(val info: NotebookInfo) : Entry()
    }

    private var entries: List<Entry> = emptyList()

    /** Pasta aberta agora (null = estante principal). */
    private var currentFolder: String? = null

    /** "Voltar" dentro de uma pasta sobe para a pasta de cima (na estante principal, sai do app). */
    private val backInsideFolder = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            openFolder(folders.firstOrNull { it.id == currentFolder }?.parent)
        }
    }

    private val pickPdf = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importPdf(uri)
    }

    // Volta da tela do Google onde você escolhe a conta e permite o acesso ao Drive.
    private val driveConsent = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        if (res.resultCode == RESULT_OK) {
            try {
                val r = Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(res.data)
                if (r.accessToken != null) onDriveConnected()
            } catch (e: Exception) {
                driveError(e)
            }
        } else {
            // O Google devolve "cancelado" também quando o app não está registrado direito no Google Cloud.
            val err = runCatching {
                Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(res.data)
            }.exceptionOrNull()
            driveSetupHelp((err as? ApiException)?.statusCode, err?.message)
        }
    }

    /** Explica o que conferir no Google Cloud quando o Google não deixa conectar. */
    private fun driveSetupHelp(code: Int?, detail: String?) {
        MaterialAlertDialogBuilder(this)
            .setTitle("O Google não deixou conectar")
            .setMessage(
                "Isso quase sempre quer dizer que falta (ou está diferente) o registro do app no Google Cloud. " +
                    "Confira, no projeto do console.cloud.google.com:\n\n" +
                    "1. Google Drive API: ATIVADA.\n" +
                    "2. Tela de permissão OAuth / Público: app PUBLICADO (\"Em produção\"), " +
                    "ou o seu e-mail incluído em \"Usuários de teste\".\n" +
                    "3. Credenciais: um ID do cliente OAuth do tipo ANDROID com\n" +
                    "   pacote: com.boasnotas\n" +
                    "   SHA-1: 89:04:C6:C0:8C:C0:D6:F5:30:5F:8D:B6:92:64:62:8F:F0:AF:04:E3\n\n" +
                    "Depois de corrigir, espere uns 5 minutos e tente de novo.\n\n" +
                    "(código do Google: ${code ?: "-"} ${detail?.take(120) ?: ""})",
            )
            .setPositiveButton("OK", null)
            .show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_library)
        findViewById<View>(R.id.root).applySystemBarPadding()
        store = NotebookStore(this)

        listView = findViewById(R.id.list)
        empty = findViewById(R.id.empty)
        val spans = max(2, resources.configuration.screenWidthDp / 190)
        listView.layoutManager = GridLayoutManager(this, spans)
        listView.adapter = adapter

        findViewById<View>(R.id.fab).setOnClickListener { newNotebookDialog() }
        findViewById<View>(R.id.btnImport).setOnClickListener { pickPdf.launch(arrayOf("application/pdf")) }
        findViewById<View>(R.id.btnSettings).setOnClickListener { SettingsDialog.show(this, AppSettings(this)) }
        findViewById<View>(R.id.btnSearch).setOnClickListener { startActivity(Intent(this, SearchActivity::class.java)) }
        findViewById<View>(R.id.btnDrive).setOnClickListener { driveDialog() }
        findViewById<View>(R.id.btnNewFolder).setOnClickListener { newFolderDialog() }
        findViewById<View>(R.id.btnUp).setOnClickListener { openFolder(folders.firstOrNull { it.id == currentFolder }?.parent) }
        currentFolder = savedInstanceState?.getString("folder")
        onBackPressedDispatcher.addCallback(this, backInsideFolder)
        HandwritingIndex.prepare(this)
        showLastCrash()

        if (savedInstanceState == null) handleIncomingPdf(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingPdf(intent)
    }

    /** PDF aberto pelo app Arquivos ou compartilhado por outro app (WhatsApp, Drive…). */
    private fun handleIncomingPdf(intent: Intent?) {
        val uri: Uri? = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            }
            else -> null
        }
        if (uri != null) importPdf(uri)
    }

    override fun onResume() {
        super.onResume()
        NotebookStore.onChanged = { refresh() }
        refresh()
    }

    override fun onPause() {
        super.onPause()
        NotebookStore.onChanged = null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("folder", currentFolder)
    }

    private fun refresh() {
        NotebookStore.io.execute {
            val list = store.list()
            val fl = store.listFolders()
            runOnUiThread {
                items = list
                folders = fl
                rebuild()
            }
        }
    }

    private fun openFolder(id: String?) {
        currentFolder = id
        rebuild()
        listView.scrollToPosition(0)
    }

    /** Monta a grade da pasta atual. Caderno numa pasta que não existe mais aparece na estante principal. */
    private fun rebuild() {
        val ids = folders.map { it.id }.toSet()
        if (currentFolder != null && currentFolder !in ids) currentFolder = null
        fun folderOf(n: NotebookInfo) = n.folder?.takeIf { it in ids }
        fun countIn(f: String) = items.count { folderOf(it) == f } + folders.count { it.parent == f }
        val here = ArrayList<Entry>()
        folders.filter { (it.parent?.takeIf { p -> p in ids }) == currentFolder }
            .forEach { here.add(Entry.Folder(it, countIn(it.id))) }
        items.filter { folderOf(it) == currentFolder }.forEach { here.add(Entry.Book(it)) }
        entries = here
        adapter.notifyDataSetChanged()
        empty.visibility = if (here.isEmpty()) View.VISIBLE else View.GONE
        (empty as TextView).text = if (currentFolder == null) {
            "Nenhum caderno ainda.\nToque em “Novo caderno” ou importe um PDF."
        } else {
            "Pasta vazia.\nCrie um caderno aqui ou mova cadernos para cá (toque longo num caderno → Mover para pasta)."
        }
        val title = findViewById<TextView>(R.id.libTitle)
        title.text = folderPath(currentFolder) ?: getString(R.string.app_name)
        findViewById<View>(R.id.btnUp).visibility = if (currentFolder != null) View.VISIBLE else View.GONE
        backInsideFolder.isEnabled = currentFolder != null
    }

    /** "Escola › Matemática" (ou null para a estante principal). */
    private fun folderPath(id: String?): String? {
        if (id == null) return null
        val names = ArrayList<String>()
        var cur: String? = id
        var guard = 0
        while (cur != null && guard++ < 20) {
            val f = folders.firstOrNull { it.id == cur } ?: break
            names.add(0, f.name)
            cur = f.parent
        }
        return names.joinToString(" › ")
    }

    // ---------------- Pastas ----------------

    private fun askName(title: String, initial: String, onOk: (String) -> Unit) {
        val input = EditText(this).apply {
            setText(initial)
            selectAll()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        val frame = LinearLayout(this).apply {
            setPadding(dpi(22), dpi(8), dpi(22), 0)
            addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(frame)
            .setPositiveButton("OK") { _, _ ->
                val t = input.text.toString().trim()
                if (t.isNotEmpty()) onOk(t)
            }
            .setNegativeButton("Cancelar", null)
            .show()
        input.requestFocus()
    }

    private fun newFolderDialog() {
        val parent = currentFolder
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpi(22), dpi(8), dpi(22), 0)
        }
        val input = EditText(this).apply {
            hint = "Nome da pasta"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        box.addView(input)
        box.addView(label("Cor da pasta"))
        var color = Palette.folders[folders.size % Palette.folders.size]
        val grid = android.widget.GridLayout(this).apply { columnCount = 6 }
        val swatches = Palette.folders.map { SwatchView(this, it) }
        swatches.forEach { sw ->
            sw.isSelected = sw.color == color
            sw.setOnClickListener {
                color = sw.color
                swatches.forEach { it.isSelected = it === sw }
            }
            grid.addView(sw)
        }
        box.addView(grid)
        MaterialAlertDialogBuilder(this)
            .setTitle("Nova pasta")
            .setView(box)
            .setPositiveButton("Criar") { _, _ ->
                val name = input.text.toString().trim().ifEmpty { "Nova pasta" }
                val c = color
                NotebookStore.io.execute { store.createFolder(name, c, parent); runOnUiThread { refresh() } }
            }
            .setNegativeButton("Cancelar", null)
            .show()
        input.requestFocus()
    }

    private fun showFolderOptions(anchor: View, f: FolderInfo) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, "Renomear")
        popup.menu.add(0, 2, 0, "Mudar a cor")
        popup.menu.add(0, 3, 0, "Mover para pasta…")
        popup.menu.add(0, 4, 0, "Apagar pasta")
        popup.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> askName("Renomear pasta", f.name) { n ->
                    NotebookStore.io.execute { store.updateFolder(f.id, name = n); runOnUiThread { refresh() } }
                }
                2 -> pickColor("Cor da pasta", Palette.folders, f.color) { c ->
                    NotebookStore.io.execute { store.updateFolder(f.id, color = c); runOnUiThread { refresh() } }
                }
                3 -> pickFolder("Mover a pasta \"${f.name}\" para…", exclude = f.id) { target ->
                    NotebookStore.io.execute { store.moveFolder(f.id, target); runOnUiThread { refresh() } }
                }
                4 -> MaterialAlertDialogBuilder(this)
                    .setTitle("Apagar a pasta \"${f.name}\"?")
                    .setMessage("Os cadernos que estão dentro dela NÃO são apagados: eles voltam para a pasta de cima.")
                    .setPositiveButton("Apagar pasta") { _, _ ->
                        NotebookStore.io.execute { store.deleteFolder(f.id); runOnUiThread { refresh() } }
                    }
                    .setNegativeButton("Cancelar", null)
                    .show()
            }
            true
        }
        popup.show()
    }

    /** Lista de pastas para escolher (ex.: mover um caderno). [exclude] some com a pasta e as de dentro dela. */
    private fun pickFolder(title: String, exclude: String? = null, onPick: (String?) -> Unit) {
        fun isInside(id: String, ancestor: String): Boolean {
            var cur: String? = id
            var guard = 0
            while (cur != null && guard++ < 20) {
                if (cur == ancestor) return true
                cur = folders.firstOrNull { it.id == cur }?.parent
            }
            return false
        }
        val options = ArrayList<Pair<String?, String>>()
        options.add(null to "Estante principal")
        folders.filter { exclude == null || !isInside(it.id, exclude) }
            .map { it.id to (folderPath(it.id) ?: it.name) }
            .sortedBy { it.second.lowercase() }
            .forEach { options.add(it) }
        if (options.size == 1 && exclude == null) {
            Toast.makeText(this, "Crie uma pasta primeiro (ícone de pasta com + no topo).", Toast.LENGTH_LONG).show()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setItems(options.map { it.second }.toTypedArray()) { _, which -> onPick(options[which].first) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun pickColor(title: String, colors: IntArray, current: Int, onPick: (Int) -> Unit) {
        val grid = android.widget.GridLayout(this).apply {
            columnCount = 6
            setPadding(dpi(18), dpi(12), dpi(18), 0)
        }
        var dialog: androidx.appcompat.app.AlertDialog? = null
        colors.forEach { c ->
            grid.addView(SwatchView(this, c).apply {
                isSelected = c == current
                setOnClickListener {
                    onPick(c)
                    dialog?.dismiss()
                }
            })
        }
        dialog = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(grid)
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // ---------------- Criar / importar ----------------

    private fun newNotebookDialog() {
        val pad = dpi(22)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dpi(8), pad, 0)
        }
        val name = EditText(this).apply {
            hint = "Nome do caderno"
            setText("Caderno ${items.size + 1}")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            selectAll()
        }
        box.addView(name)

        box.addView(label("Cor da capa"))
        var cover = Palette.covers[items.size % Palette.covers.size]
        val colors = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val swatches = Palette.covers.map { SwatchView(this, it) }
        swatches.forEach { sw ->
            sw.isSelected = sw.color == cover
            sw.setOnClickListener {
                cover = sw.color
                swatches.forEach { it.isSelected = it === sw }
            }
            colors.addView(sw)
        }
        box.addView(android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(colors)
        })

        box.addView(label("Papel"))
        val group = RadioGroup(this)
        var template = PaperTemplate.LINED
        PaperTemplate.entries.forEach { t ->
            group.addView(RadioButton(this).apply {
                id = View.generateViewId()
                text = t.label
                isChecked = t == template
                setOnCheckedChangeListener { _, c -> if (c) template = t }
            })
        }
        box.addView(group)

        MaterialAlertDialogBuilder(this)
            .setTitle("Novo caderno")
            .setView(box)
            .setPositiveButton("Criar") { _, _ ->
                val title = name.text.toString().trim().ifEmpty { "Caderno" }
                val c = cover
                val t = template
                val folder = currentFolder
                NotebookStore.io.execute {
                    val nb = store.create(title, c, t, folder)
                    runOnUiThread { EditorActivity.open(this, nb.id) }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        textSize = 14f
        setPadding(0, dpi(16), 0, dpi(6))
    }

    private fun importPdf(uri: Uri) {
        val progress = MaterialAlertDialogBuilder(this)
            .setTitle("Importando PDF…")
            .setCancelable(false)
            .show()
        val color = Palette.covers[items.size % Palette.covers.size]
        val folder = currentFolder
        NotebookStore.io.execute {
            val result = runCatching { store.importPdf(uri, color, folder) }
            runOnUiThread {
                progress.dismiss()
                result.onSuccess { EditorActivity.open(this, it.id) }
                result.onFailure {
                    Toast.makeText(this, "Não foi possível importar: ${it.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** Se o app fechou por erro da última vez, mostra o erro para poder copiar e enviar. */
    private fun showLastCrash() {
        val f = BoasNotasApp.crashFile(application)
        if (!f.exists()) return
        val text = runCatching { f.readText() }.getOrDefault("")
        f.delete()
        if (text.isBlank()) return
        val view = TextView(this).apply {
            this.text = text
            textSize = 11f
            setTextIsSelectable(true)
            setPadding(dpi(22), dpi(8), dpi(22), dpi(8))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("O app fechou por um erro")
            .setMessage("Desculpe! Copie a mensagem abaixo e mande para quem cuida do app, assim dá para corrigir.")
            .setView(android.widget.ScrollView(this).apply { addView(view) })
            .setPositiveButton("Copiar") { _, _ ->
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Erro do BoasNotas", text))
                Toast.makeText(this, "Copiado", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    // ---------------- Google Drive ----------------

    private fun driveDialog() {
        val settings = AppSettings(this)
        val b = MaterialAlertDialogBuilder(this).setTitle("Google Drive")
        if (!settings.driveEnabled) {
            b.setMessage(
                "Salve todos os cadernos automaticamente no seu Google Drive, na pasta \"BoasNotas\":\n\n" +
                    "• um PDF de cada caderno, com a sua letra do jeitinho que está na tela;\n" +
                    "• uma cópia de segurança, para restaurar os cadernos se trocar de tablet.\n\n" +
                    "O app só consegue ver os arquivos que ele mesmo criou no seu Drive.",
            )
            b.setPositiveButton("Conectar") { _, _ -> connectDrive() }
            b.setNegativeButton("Agora não", null)
        } else {
            val status = settings.driveStatus.ifEmpty { "Conectado. Os cadernos são salvos alguns segundos depois que você sai deles." }
            b.setMessage(status)
            b.setPositiveButton("Salvar tudo agora") { _, _ ->
                SyncWorker.scheduleAll(this)
                Toast.makeText(this, "Enviando os cadernos para o Drive…", Toast.LENGTH_SHORT).show()
            }
            b.setNeutralButton("Restaurar do Drive") { _, _ -> restoreFromDrive() }
            b.setNegativeButton("Desconectar") { _, _ ->
                settings.driveEnabled = false
                settings.driveStatus = ""
                Toast.makeText(this, "O app não vai mais salvar no Drive (os arquivos que já estão lá continuam).", Toast.LENGTH_LONG).show()
            }
        }
        b.show()
    }

    private fun connectDrive() {
        Identity.getAuthorizationClient(this).authorize(DriveSync.authRequest())
            .addOnSuccessListener { r ->
                val pending = r.pendingIntent
                if (r.hasResolution() && pending != null) {
                    driveConsent.launch(IntentSenderRequest.Builder(pending.intentSender).build())
                } else {
                    onDriveConnected()
                }
            }
            .addOnFailureListener { driveError(it) }
    }

    private fun onDriveConnected() {
        val settings = AppSettings(this)
        settings.driveEnabled = true
        settings.driveStatus = "Conectado. Enviando os cadernos…"
        SyncWorker.scheduleAll(this)
        MaterialAlertDialogBuilder(this)
            .setTitle("Google Drive conectado ✓")
            .setMessage(
                "Os cadernos estão sendo enviados agora para a pasta \"BoasNotas\" do seu Drive. " +
                    "Daqui pra frente, cada caderno é salvo sozinho alguns segundos depois que você sai dele.\n\n" +
                    "Quer trazer para este tablet cadernos que já estão no Drive (de outro aparelho)?",
            )
            .setPositiveButton("OK", null)
            .setNeutralButton("Restaurar do Drive") { _, _ -> restoreFromDrive() }
            .show()
    }

    private fun restoreFromDrive() {
        val progress = MaterialAlertDialogBuilder(this)
            .setTitle("Procurando cadernos no Drive…")
            .setCancelable(false)
            .show()
        val app = applicationContext
        Thread {
            val result = runCatching { DriveSync.restoreMissing(app) }
            runOnUiThread {
                progress.dismiss()
                result.onSuccess { n ->
                    Toast.makeText(
                        this,
                        if (n == 0) "Nenhum caderno novo no Drive: todos já estão neste tablet." else "$n caderno(s) restaurado(s)",
                        Toast.LENGTH_LONG,
                    ).show()
                    refresh()
                }
                result.onFailure { driveError(it) }
            }
        }.start()
    }

    private fun driveError(e: Throwable) {
        val code = (e as? ApiException)?.statusCode
        if (code == CommonStatusCodes.DEVELOPER_ERROR || e.message?.contains("10:") == true) {
            driveSetupHelp(code, e.message)
            return
        }
        val msg = e.message ?: e.toString()
        MaterialAlertDialogBuilder(this)
            .setTitle("Não foi possível usar o Google Drive")
            .setMessage(msg)
            .setPositiveButton("OK", null)
            .show()
    }

    // ---------------- Opções do caderno (toque longo) ----------------

    private fun showOptions(anchor: View, info: NotebookInfo) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, "Renomear")
        popup.menu.add(0, 2, 0, "Mudar a cor da capa")
        popup.menu.add(0, 4, 0, "Mover para pasta…")
        popup.menu.add(0, 3, 0, "Apagar")
        popup.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> rename(info)
                2 -> changeCover(info)
                3 -> confirmDelete(info)
                4 -> pickFolder("Mover \"${info.title}\" para…") { target ->
                    NotebookStore.io.execute { store.moveToFolder(info.id, target); runOnUiThread { refresh() } }
                }
            }
            true
        }
        popup.show()
    }

    private fun rename(info: NotebookInfo) {
        val input = EditText(this).apply {
            setText(info.title)
            selectAll()
        }
        val frame = LinearLayout(this).apply {
            setPadding(dpi(22), dpi(8), dpi(22), 0)
            addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Renomear")
            .setView(frame)
            .setPositiveButton("Salvar") { _, _ ->
                val t = input.text.toString().trim()
                if (t.isNotEmpty()) NotebookStore.io.execute { store.rename(info.id, t); runOnUiThread { refresh() } }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun changeCover(info: NotebookInfo) {
        pickColor("Cor da capa", Palette.covers, info.coverColor) { c ->
            NotebookStore.io.execute { store.setCoverColor(info.id, c); runOnUiThread { refresh() } }
        }
    }

    private fun confirmDelete(info: NotebookInfo) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Apagar \"${info.title}\"?")
            .setMessage("O caderno e todas as páginas serão apagados. Isso não pode ser desfeito.")
            .setPositiveButton("Apagar") { _, _ ->
                NotebookStore.io.execute { store.delete(info.id); runOnUiThread { refresh() } }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // ---------------- Lista ----------------

    private inner class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val cover: View = v.findViewById(R.id.cover)
        val name: TextView = v.findViewById(R.id.name)
        val info: TextView = v.findViewById(R.id.info)
        val coverTitle: TextView? = v.findViewById(R.id.coverTitle)
        val folderIcon: ImageView? = v.findViewById(R.id.folderIcon)
    }

    private inner class NotebookAdapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = entries.size

        override fun getItemViewType(position: Int) = if (entries[position] is Entry.Folder) 1 else 0

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val layout = if (viewType == 1) R.layout.item_folder else R.layout.item_notebook
            val v = LayoutInflater.from(parent.context).inflate(layout, parent, false)
            // Capa com proporção de folha A4
            val spans = (listView.layoutManager as GridLayoutManager).spanCount
            val listW = if (parent.width > 0) parent.width else resources.displayMetrics.widthPixels
            val colW = (listW - parent.paddingLeft - parent.paddingRight) / spans - dpi(24)
            if (colW > 0) v.findViewById<View>(R.id.cover).layoutParams.height = (colW * 1.38f).toInt()
            return Holder(v)
        }

        override fun onBindViewHolder(h: Holder, position: Int) {
            when (val e = entries[position]) {
                is Entry.Folder -> {
                    h.folderIcon?.imageTintList = ColorStateList.valueOf(e.folder.color)
                    h.name.text = e.folder.name
                    h.info.text = if (e.count == 1) "1 item" else "${e.count} itens"
                    h.itemView.setOnClickListener { openFolder(e.folder.id) }
                    h.itemView.setOnLongClickListener { showFolderOptions(h.itemView, e.folder); true }
                }
                is Entry.Book -> {
                    val item = e.info
                    h.cover.backgroundTintList = ColorStateList.valueOf(item.coverColor)
                    h.coverTitle?.text = item.title
                    h.name.text = item.title
                    val ago = DateUtils.getRelativeTimeSpanString(item.modified, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
                    h.info.text = "${item.pageCount} pág. · $ago"
                    h.itemView.setOnClickListener { EditorActivity.open(this@LibraryActivity, item.id) }
                    h.itemView.setOnLongClickListener { showOptions(h.itemView, item); true }
                }
            }
        }
    }
}
