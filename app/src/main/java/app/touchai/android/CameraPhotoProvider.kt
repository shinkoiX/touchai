package app.touchai.android

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

class CameraPhotoProvider : FileProvider() {
    companion object {
        fun createPhoto(context: Context): Uri {
            val directory = File(context.cacheDir, "camera").apply { mkdirs() }
            val file = File.createTempFile("photo-", ".jpg", directory)
            return getUriForFile(context, "${context.packageName}.camera", file)
        }
    }
}
