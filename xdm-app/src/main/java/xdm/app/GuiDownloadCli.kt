package xdm.app

import xdm.app.utils.validateURL

data class GuiDownloadRequest(
    val url: String,
    val fileName: String?,
    val outputDir: String? = null,
)

class GuiDownloadUsageException(message: String) : Exception(message)

/** Parses the GUI download-launch form without changing the argv used for single-instance handoff. */
object GuiDownloadCli {
    private const val GUI_DOWNLOAD = "--gui-download"
    private const val FILE_NAME = "--file-name"
    private const val OUTPUT_DIR = "--output-dir"
    private val otherLaunchFlags = setOf("--minimized", "--no-gc")

    fun parse(args: Array<String>): GuiDownloadRequest? {
        val flagCount = args.count { it == GUI_DOWNLOAD || it.startsWith("$GUI_DOWNLOAD=") }
        if (flagCount == 0) return null
        if (flagCount > 1) throw GuiDownloadUsageException("$GUI_DOWNLOAD may be used only once")

        var url: String? = null
        var fileName: String? = null
        var fileNameSeen = false
        var outputDir: String? = null
        var outputDirSeen = false
        var i = 0
        while (i < args.size) {
            val arg = args[i++]
            when {
                arg == GUI_DOWNLOAD -> {
                    if (i == args.size || args[i].startsWith("--")) {
                        throw GuiDownloadUsageException("$GUI_DOWNLOAD needs a URL")
                    }
                    url = args[i++]
                }

                arg.startsWith("$GUI_DOWNLOAD=") -> {
                    url = arg.substringAfter('=')
                    if (url.isNullOrBlank()) throw GuiDownloadUsageException("$GUI_DOWNLOAD needs a URL")
                }

                arg == FILE_NAME -> {
                    if (fileNameSeen) throw GuiDownloadUsageException("$FILE_NAME may be used only once")
                    fileNameSeen = true
                    if (i == args.size || args[i].startsWith("--")) {
                        throw GuiDownloadUsageException("$FILE_NAME needs a name")
                    }
                    fileName = args[i++]
                }

                arg.startsWith("$FILE_NAME=") -> {
                    if (fileNameSeen) throw GuiDownloadUsageException("$FILE_NAME may be used only once")
                    fileNameSeen = true
                    fileName = arg.substringAfter('=')
                }

                arg == OUTPUT_DIR -> {
                    if (outputDirSeen) throw GuiDownloadUsageException("$OUTPUT_DIR may be used only once")
                    outputDirSeen = true
                    if (i == args.size || args[i].startsWith("--")) {
                        throw GuiDownloadUsageException("$OUTPUT_DIR needs a folder")
                    }
                    outputDir = args[i++]
                }

                arg.startsWith("$OUTPUT_DIR=") -> {
                    if (outputDirSeen) throw GuiDownloadUsageException("$OUTPUT_DIR may be used only once")
                    outputDirSeen = true
                    outputDir = arg.substringAfter('=')
                }

                arg in otherLaunchFlags -> Unit
                arg.startsWith("-") -> throw GuiDownloadUsageException("Unknown GUI download option: $arg")
                else -> throw GuiDownloadUsageException("Only one URL may be supplied with $GUI_DOWNLOAD")
            }
        }

        val downloadUrl = url?.takeIf { it.isNotBlank() }
            ?: throw GuiDownloadUsageException("$GUI_DOWNLOAD needs a URL")
        if (!validateURL(downloadUrl)) {
            throw GuiDownloadUsageException("$GUI_DOWNLOAD requires a valid HTTP(S) URL: $downloadUrl")
        }
        if (fileNameSeen && fileName.isNullOrBlank()) {
            throw GuiDownloadUsageException("$FILE_NAME needs a name")
        }
        if (outputDirSeen && outputDir.isNullOrBlank()) {
            throw GuiDownloadUsageException("$OUTPUT_DIR needs a folder")
        }
        return GuiDownloadRequest(downloadUrl, fileName, outputDir)
    }
}
