package xdm.app.utils

import xdm.app.AppContext
import xdm.core.downloaders.HttpDownloadTaskInfo
import xdm.core.util.CoreUtils
import xdm.core.util.FileUtils

/** A plain link as the New download window takes it, filed by the category rules like a browser download. */
fun linkTask(url: String): HttpDownloadTaskInfo {
    val name = FileUtils.getFileName(url)
    val (categoryId, folder) = captureDestination(name, url, null)
    return HttpDownloadTaskInfo(
        id = CoreUtils.uniqueId(), url = url, fileName = name, respectFileName = false, cookie = null, headers = null,
        origin = null, categoryId = categoryId, targetFolder = folder, maxPiece = AppContext.config.maxSegments,
        authInfo = null, knownFileSize = null,
    )
}
