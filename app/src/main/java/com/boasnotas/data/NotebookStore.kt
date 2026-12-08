package com.boasnotas.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import com.boasnotas.model.Notebook
import com.boasnotas.model.NotebookCodec
import com.boasnotas.model.Page
import com.boasnotas.model.PaperTemplate
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Resumo de um caderno, usado na tela inicial (sem carregar os traços). */
data class NotebookInfo(
    val id: String,
    val title: String,
    val coverColor: Int,
    val modified: Long,
    val pageCount: Int,
    val thumbnail: File,
    /** Pasta onde o caderno está (null = estante principal). */
    val folder: String? = null,
)

/** Uma pasta da estante. [parent] = pasta "mãe" (null = estante principal). */
data class FolderInfo(val id: String, val name: String, val color: Int, val parent: String?)

/**
 * Guarda os cadernos na memória interna do app:
 *   files/notebooks/<id>/meta.json   título, cor, datas
 *   files/notebooks/<id>/pages.bin   páginas e traços
 *   files/notebooks/<id>/source.pdf  PDF importado (se houver)
 *   files/notebooks/<id>/thumb.png   miniatura da 1ª página
 */
class NotebookStore(context: Context) {
    private val appContext = context.applicationContext
    private val root = File(appContext.filesDir, "notebooks").apply { mkdirs() }

    private fun dir(id: String) = File(root, id)
    fun notebookDir(id: String) = dir(id)
    fun assetsDir(id: String) = File(dir(id), "assets")
    fun exists(id: String) = File(dir(id), "meta.json").exists()
    val rootDir: File get() = root
    fun pdfFile(id: String) = File(dir(id), "source.pdf")
    fun thumbFile(id: String) = File(dir(id), "thumb.png")

    @Synchronized
    fun list(): List<NotebookInfo> {
        val dirs = root.listFiles { f -> f.isDirectory } ?: return emptyList()
        return dirs.mapNotNull { d ->
            try {
                val m = JSONObject(File(d, "meta.json").readText())
                NotebookInfo(
                    id = d.name,
                    title = m.optString("title", "Caderno"),
                    coverColor = m.optInt("coverColor", DEFAULT_COVER),
                    modified = m.optLong("modified", d.lastModified()),
                    pageCount = m.optInt("pageCount", 0),
                    thumbnail = File(d, "thumb.png"),
                    folder = m.optString("folder", "").ifEmpty { null },
                )
            } catch (e: Exception) {
                null
            }
        }.sortedByDescending { it.modified }
    }

    fun load(id: String): Notebook {
        val d = dir(id)
        val m = JSONObject(File(d, "meta.json").readText())
        val pages = File(d, "pages.bin").inputStream().use { NotebookCodec.read(it) }
        if (pages.isEmpty()) pages.add(newPage(PaperTemplate.LINED))
        return Notebook(
            id = id,
            title = m.optString("title", "Caderno"),
            coverColor = m.optInt("coverColor", DEFAULT_COVER),
            created = m.optLong("created", System.currentTimeMillis()),
            modified = m.optLong("modified", System.currentTimeMillis()),
            defaultTemplate = PaperTemplate.fromOrdinal(m.optInt("template", PaperTemplate.LINED.ordinal)),
            hasPdf = m.optBoolean("hasPdf", false),
            pages = pages,
        )
    }

    /** Salva tudo. [pages] deve ser uma cópia (veja Page.snapshot) — pode rodar em outra thread. */
    @Synchronized
    fun save(nb: NotebookMeta, pages: List<Page>) {
        val d = dir(nb.id).apply { mkdirs() }
        val tmp = File(d, "pages.bin.tmp")
        FileOutputStream(tmp).use { out ->
            NotebookCodec.write(out, pages)
            out.fd.sync()
        }
        if (!tmp.renameTo(File(d, "pages.bin"))) {
            File(d, "pages.bin").delete()
            tmp.renameTo(File(d, "pages.bin"))
        }
        writeMeta(nb, pages.size)
    }

    @Synchronized
    fun writeMeta(nb: NotebookMeta, pageCount: Int) {
        val d = dir(nb.id).apply { mkdirs() }
        // começa do meta.json que já existe, para não perder o que o editor não conhece (ex.: a pasta)
        val old = File(d, "meta.json")
        val m = (if (old.exists()) runCatching { JSONObject(old.readText()) }.getOrNull() else null) ?: JSONObject()
        m.put("title", nb.title)
            .put("coverColor", nb.coverColor)
            .put("created", nb.created)
            .put("modified", nb.modified)
            .put("template", nb.defaultTemplate.ordinal)
            .put("hasPdf", nb.hasPdf)
            .put("pageCount", pageCount)
        val tmp = File(d, "meta.json.tmp")
        tmp.writeText(m.toString())
        if (!tmp.renameTo(File(d, "meta.json"))) {
            File(d, "meta.json").delete()
            tmp.renameTo(File(d, "meta.json"))
        }
    }

    @Synchronized
    fun saveThumbnail(id: String, bitmap: Bitmap) {
        val f = thumbFile(id)
        val tmp = File(f.parentFile, "thumb.png.tmp")
        FileOutputStream(tmp).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        tmp.renameTo(f)
    }

    fun rename(id: String, title: String) = updateMeta(id) { it.put("title", title) }

    fun setCoverColor(id: String, color: Int) = updateMeta(id) { it.put("coverColor", color) }

    fun moveToFolder(id: String, folder: String?) = updateMeta(id) {
        if (folder == null) it.remove("folder") else it.put("folder", folder)
    }

    // ---------------- Pastas ----------------

    private val foldersFile = File(appContext.filesDir, "folders.json")

    @Synchronized
    fun listFolders(): List<FolderInfo> = try {
        val arr = JSONObject(foldersFile.readText()).getJSONArray("folders")
        (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            FolderInfo(
                o.getString("id"), o.optString("name", "Pasta"), o.optInt("color", DEFAULT_FOLDER),
                o.optString("parent", "").ifEmpty { null },
            )
        }.sortedBy { it.name.lowercase() }
    } catch (e: Exception) {
        emptyList()
    }

    @Synchronized
    private fun writeFolders(list: List<FolderInfo>) {
        val arr = org.json.JSONArray()
        list.forEach { f ->
            val o = JSONObject().put("id", f.id).put("name", f.name).put("color", f.color)
            if (f.parent != null) o.put("parent", f.parent)
            arr.put(o)
        }
        val tmp = File(foldersFile.parentFile, "folders.json.tmp")
        tmp.writeText(JSONObject().put("folders", arr).toString())
        if (!tmp.renameTo(foldersFile)) {
            foldersFile.delete()
            tmp.renameTo(foldersFile)
        }
    }

    @Synchronized
    fun createFolder(name: String, color: Int, parent: String?): FolderInfo {
        val f = FolderInfo(newId(), name, color, parent)
        writeFolders(listFolders() + f)
        return f
    }

    @Synchronized
    fun updateFolder(id: String, name: String? = null, color: Int? = null) {
        writeFolders(listFolders().map { if (it.id == id) it.copy(name = name ?: it.name, color = color ?: it.color) else it })
    }

    /** Apaga a pasta. O que estava dentro (cadernos e subpastas) sobe para a pasta de cima. */
    @Synchronized
    fun deleteFolder(id: String) {
        val all = listFolders()
        val folder = all.firstOrNull { it.id == id } ?: return
        writeFolders(all.filter { it.id != id }.map { if (it.parent == id) it.copy(parent = folder.parent) else it })
        list().filter { it.folder == id }.forEach { moveToFolder(it.id, folder.parent) }
    }

    /** Move uma pasta para dentro de outra (sem deixar uma pasta entrar nela mesma). */
    @Synchronized
    fun moveFolder(id: String, parent: String?) {
        val all = listFolders()
        var p = parent
        while (p != null) {
            if (p == id) return
            p = all.firstOrNull { it.id == p }?.parent
        }
        writeFolders(all.map { if (it.id == id) it.copy(parent = parent) else it })
    }

    private fun updateMeta(id: String, change: (JSONObject) -> Unit) {
        val f = File(dir(id), "meta.json")
        val m = JSONObject(f.readText())
        change(m)
        f.writeText(m.toString())
    }

    fun delete(id: String) {
        dir(id).deleteRecursively()
    }

    fun create(title: String, coverColor: Int, template: PaperTemplate, folder: String? = null): Notebook {
        val now = System.currentTimeMillis()
        val nb = Notebook(
            id = UUID.randomUUID().toString(),
            title = title,
            coverColor = coverColor,
            created = now,
            modified = now,
            defaultTemplate = template,
            hasPdf = false,
            pages = mutableListOf(newPage(template)),
        )
        save(NotebookMeta.of(nb), nb.pages.map { it.snapshot() })
        if (folder != null) moveToFolder(nb.id, folder)
        return nb
    }

    /** Copia o PDF para dentro do app e cria um caderno com uma página por página do PDF. */
    fun importPdf(uri: Uri, coverColor: Int, folder: String? = null): Notebook {
        val id = UUID.randomUUID().toString()
        val d = dir(id).apply { mkdirs() }
        val pdf = pdfFile(id)
        try {
            val input = appContext.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Não foi possível abrir o arquivo")
            input.use { inp -> FileOutputStream(pdf).use { inp.copyTo(it) } }

            val pages = ArrayList<Page>()
            ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                PdfRenderer(fd).use { renderer ->
                    for (i in 0 until renderer.pageCount) {
                        renderer.openPage(i).use { p ->
                            pages.add(
                                Page(
                                    newId(), PaperTemplate.BLANK,
                                    p.width.toFloat(), p.height.toFloat(), pdfPageIndex = i,
                                ),
                            )
                        }
                    }
                }
            }
            if (pages.isEmpty()) throw IllegalStateException("O PDF não tem páginas")
            val now = System.currentTimeMillis()
            val nb = Notebook(
                id = id,
                title = displayName(uri)?.removeSuffix(".pdf")?.removeSuffix(".PDF") ?: "PDF importado",
                coverColor = coverColor,
                created = now,
                modified = now,
                defaultTemplate = PaperTemplate.LINED,
                hasPdf = true,
                pages = pages,
            )
            save(NotebookMeta.of(nb), pages)
            if (folder != null) moveToFolder(nb.id, folder)
            return nb
        } catch (e: Exception) {
            d.deleteRecursively()
            throw e
        }
    }

    private fun displayName(uri: Uri): String? = try {
        appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    } catch (e: Exception) {
        null
    }

    companion object {
        const val DEFAULT_COVER = 0xFF3F51B5.toInt()
        const val DEFAULT_FOLDER = 0xFF5C8DF6.toInt()

        /** Uma única fila para ler/gravar arquivos: garante a ordem (salvar antes de listar). */
        val io: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "boasnotas-io") }

        private val main = Handler(Looper.getMainLooper())

        /** Avisado (na thread principal) quando algum caderno é salvo. */
        var onChanged: (() -> Unit)? = null

        fun notifyChanged() {
            main.post { onChanged?.invoke() }
        }

        fun newId(): String = UUID.randomUUID().toString()

        fun newPage(template: PaperTemplate) =
            Page(newId(), template, Page.A4_WIDTH, Page.A4_HEIGHT)
    }
}

/** Os dados do caderno que vão para o meta.json (cópia segura para salvar em segundo plano). */
data class NotebookMeta(
    val id: String,
    val title: String,
    val coverColor: Int,
    val created: Long,
    val modified: Long,
    val defaultTemplate: PaperTemplate,
    val hasPdf: Boolean,
) {
    companion object {
        fun of(nb: Notebook) =
            NotebookMeta(nb.id, nb.title, nb.coverColor, nb.created, nb.modified, nb.defaultTemplate, nb.hasPdf)
    }
}
