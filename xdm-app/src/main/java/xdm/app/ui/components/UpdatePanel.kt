package xdm.app.ui.components

import xdm.app.AppContext
import xdm.app.I8N.text
import xdm.app.OS
import xdm.app.update.AppUpdater
import xdm.app.update.UpdateInfo
import xdm.app.utils.RemixIcon
import xdm.app.utils.detectOS
import xdm.app.utils.openInDefaultBrowser
import xdm.core.util.Logger
import java.io.File
import java.util.concurrent.ExecutionException
import javax.swing.JOptionPane
import javax.swing.SwingWorker

/** Shows a newer release and handles the user's update action on the EDT. */
class UpdatePanel : BannerPanel(RemixIcon.INSTALL_FILL, "BTN_UPDATE_NOW", "BTN_UPDATE_DISMISS") {

    private var update: UpdateInfo? = null
    private var installer: File? = null

    init {
        actionButton.addActionListener { update?.let(::startUpdate) }
        badgeLabel.apply {
            text = text("UPDATE_PRE_RELEASE")
            toolTipText = text("UPDATE_PRE_RELEASE_TIP")
        }
    }

    fun showUpdate(info: UpdateInfo) {
        update = info
        installer = null
        badgeLabel.isVisible = info.isPreRelease
        messageLabel.text = String.format(
            text(if (info.isPreRelease) "UPDATE_AVAILABLE_PRE_RELEASE" else "UPDATE_AVAILABLE"), info.latestVersion
        )
        actionButton.text = updateActionText(info)
        actionButton.isEnabled = true
        setShown(true)
    }

    private fun startUpdate(info: UpdateInfo) {
        val asset = info.installer
        if (asset == null) {
            openInDefaultBrowser(info.downloadUrl)
            return
        }
        installer?.let {
            openInstaller(info, it)
            return
        }
        actionButton.text = text("UPDATE_DOWNLOADING")
        actionButton.isEnabled = false
        object : SwingWorker<File, Unit>() {
            override fun doInBackground(): File = AppUpdater.download(asset)

            override fun done() {
                try {
                    val file = get()
                    installer = file
                    openInstaller(info, file)
                } catch (e: ExecutionException) {
                    failed(info, e.cause ?: e)
                }
            }
        }.execute()
    }

    private fun openInstaller(info: UpdateInfo, file: File) {
        // The Windows MSI closes XDM during installation. Keep current transfers out of that path.
        if (detectOS() == OS.Windows && AppContext.downloader.hasPendingDownloads()) {
            messageLabel.text = text("UPDATE_WAIT_FOR_DOWNLOADS")
            actionButton.text = text("UPDATE_INSTALL")
            actionButton.isEnabled = true
            return
        }
        actionButton.text = text(if (detectOS() == OS.Linux) "UPDATE_INSTALLING" else "UPDATE_OPENING_INSTALLER")
        actionButton.isEnabled = false
        object : SwingWorker<Boolean, Unit>() {
            override fun doInBackground(): Boolean = AppUpdater.openInstaller(file)

            override fun done() {
                try {
                    val installed = get()
                    messageLabel.text = text(if (installed) "UPDATE_INSTALLED" else "UPDATE_INSTALLER_OPENED")
                    actionButton.text = updateActionText(info)
                    actionButton.isEnabled = !installed
                    installer = null
                } catch (e: ExecutionException) {
                    failed(info, e.cause ?: e)
                }
            }
        }.execute()
    }

    private fun failed(info: UpdateInfo, cause: Throwable) {
        Logger.error("UPDATE", "In-app update failed", cause)
        installer = null
        messageLabel.text = text("UPDATE_FAILED")
        actionButton.text = updateActionText(info)
        actionButton.isEnabled = true
        val options = arrayOf(text("UPDATE_OPEN_DOWNLOADS"), text("LBL_CLOSE"))
        val answer = JOptionPane.showOptionDialog(
            this, text("UPDATE_FAILED"), text("UPDATE_NOTIFY_TITLE"), JOptionPane.DEFAULT_OPTION,
            JOptionPane.WARNING_MESSAGE, null, options, options[1],
        )
        if (answer == 0) openInDefaultBrowser(info.downloadUrl)
    }

    private fun updateActionText(info: UpdateInfo): String = text(when {
        info.installer == null -> "UPDATE_OPEN_DOWNLOADS"
        detectOS() == OS.Linux -> "UPDATE_DOWNLOAD_AND_INSTALL"
        else -> "UPDATE_DOWNLOAD"
    })
}
