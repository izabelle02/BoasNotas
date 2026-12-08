package com.boasnotas.ui

import com.boasnotas.model.ImageItem
import com.boasnotas.model.Stroke
import com.boasnotas.model.TextBox
import java.io.File

/** A "área de transferência" do laço: vale para todas as páginas e cadernos (enquanto o app está aberto). */
object InkClipboard {
    var strokes: List<Stroke> = emptyList()
        private set
    var texts: List<TextBox> = emptyList()
        private set
    var images: List<ImageItem> = emptyList()
        private set
    /** Pasta de imagens do caderno de onde as imagens foram copiadas. */
    var assetsDir: File? = null
        private set

    val hasContent get() = strokes.isNotEmpty() || texts.isNotEmpty() || images.isNotEmpty()

    fun set(strokes: List<Stroke>, texts: List<TextBox>, images: List<ImageItem>, assetsDir: File?) {
        this.strokes = strokes.toList()
        this.texts = texts.toList()
        this.images = images.toList()
        this.assetsDir = assetsDir
    }
}
