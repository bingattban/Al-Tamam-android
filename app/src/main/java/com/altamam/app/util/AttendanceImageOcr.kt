package com.altamam.app.util

import android.content.Context
import android.graphics.ImageDecoder
import android.net.Uri
import com.altamam.app.model.DomainException
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File

/** Local OCR only. Bounded decoding; no image or recognized text is logged or uploaded. */
internal object AttendanceImageOcr {
    private val lock = Any()
    fun recognize(context: Context, uri: Uri, checkAccess: () -> Unit): String = synchronized(lock) {
        checkAccess()
        if (uri.scheme != "content") throw DomainException("مصدر الصورة غير صالح")
        val dataDir = File(context.noBackupFilesDir, "attendance_ocr")
        val models = File(dataDir, "tessdata")
        if (!models.isDirectory && !models.mkdirs()) throw DomainException("تعذر تجهيز قارئ الصور")
        for (language in listOf("ara", "eng")) {
            val target = File(models, "$language.traineddata")
            if (!target.isFile) {
                val temp = File(models, "$language.tmp")
                try {
                    context.assets.open("ocr/tessdata/$language.traineddata").use { input -> temp.outputStream().use { input.copyTo(it) } }
                    if (!temp.renameTo(target)) throw DomainException("تعذر تجهيز نموذج القراءة")
                } finally { temp.delete() }
            }
        }
        checkAccess()
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
            val w = info.size.width; val h = info.size.height
            if (w <= 0 || h <= 0 || w.toLong() * h > 100_000_000L) throw DomainException("الصورة كبيرة جدا؛ قص الكشف أولا")
            val scale = minOf(1.0, 3000.0 / maxOf(w, h))
            decoder.setTargetSize(maxOf(1, (w * scale).toInt()), maxOf(1, (h * scale).toInt()))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        try {
            checkAccess()
            val tess = TessBaseAPI()
            try {
                if (!tess.init(dataDir.absolutePath, "ara+eng")) throw DomainException("تعذر تشغيل قارئ الصور")
                tess.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)
                tess.setImage(bitmap)
                checkAccess()
                val text = tess.getUTF8Text().orEmpty().trim()
                checkAccess()
                if (text.isBlank() || text.length > 100_000) throw DomainException("تعذر قراءة النص؛ استخدم صورة واضحة أو قسم الكشف")
                text
            } finally { tess.recycle() }
        } finally { bitmap.recycle() }
    }
}
