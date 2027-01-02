// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.download

import android.content.Context
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import xdm.android.BottomSheet
import xdm.android.MainActivity
import xdm.android.R
import xdm.android.storage.DocIds
import xdm.android.storage.Volume
import java.io.File

/**
 * Where downloads go (private-docs/docs/android-app.md §6.3): `Download/XDM` on each volume, or any folder
 * through the system picker, plus the streaming temp files setting.
 *
 * A volume's `Download/XDM` is written by path where Android allows it (phone storage; SD cards on 11+).
 * Every choice except phone storage also asks for a grant in the system picker, opened at that folder, so
 * XDM can still write there after a reinstall, and on SD cards before Android 11 at all.
 */
object StorageDialog {
    fun show(activity: MainActivity) {
        val downloads = Downloads.instance
        val settings = downloads.settings
        downloads.storage.refresh()
        val volumes = downloads.storage.volumes()
        val pad = (20 * activity.resources.displayMetrics.density).toInt()

        val group = RadioGroup(activity)
        volumes.forEachIndexed { i, v ->
            group.addView(RadioButton(activity).apply {
                id = i + 1
                text = activity.getString(R.string.save_in_volume, v.label)
                isChecked = settings.baseFolder == xdmFolder(v)
            })
        }
        val other = RadioButton(activity).apply { id = volumes.size + 1; setText(R.string.save_in_other) }
        group.addView(other)
        val current = TextView(activity).apply {
            text = activity.getString(R.string.save_in_current, LocationLabels.of(activity, settings.baseFolder))
            setPadding(0, 0, 0, pad / 2)
        }
        val sort = CheckBox(activity).apply { setText(R.string.sort_by_type); isChecked = settings.sortByType }
        val segments = CheckBox(activity).apply { setText(R.string.segments_on_phone); isChecked = settings.segmentsOnPhone }
        val segmentsHint = TextView(activity).apply { setText(R.string.segments_on_phone_hint) }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, pad / 2, 0, 0)
            addView(current)
            addView(group)
            addView(sort)
            addView(segments)
            addView(segmentsHint)
        }
        BottomSheet(activity, activity.getString(R.string.save_in)).add(content)
            .buttons(R.string.action_done) {
                settings.sortByType = sort.isChecked
                settings.segmentsOnPhone = segments.isChecked
                // Sorting by type may have been switched on: its folders exist from now.
                Downloads.instance.prepareFolders()
                val checked = group.checkedRadioButtonId
                when {
                    checked == other.id -> pickAnywhere(activity)
                    checked in 1..volumes.size -> choose(activity, volumes[checked - 1])
                }
                true
            }
            .show()
    }

    private fun xdmFolder(v: Volume) = File(File(v.root, "Download"), "XDM").path

    private fun choose(activity: MainActivity, v: Volume) {
        val downloads = Downloads.instance
        val target = xdmFolder(v)
        // Android 7–10, the phone's storage: the storage permission is all it needs, no folder picker.
        if (v.primary && downloads.storage.needsPermission(target)) {
            StorageAccess.ensure(activity, target) {
                downloads.settings.setBaseFolder(target)
                downloads.prepareFolders()
            }
            return
        }
        val byPath = downloads.storage.pathWritable(target) && (File(target).isDirectory || File(target).mkdirs())
        if (v.primary && byPath) {
            downloads.settings.setBaseFolder(target)
            downloads.prepareFolders()
            return
        }
        // The picker refuses Download/ itself on 11+; with Download/XDM created by path it opens right there.
        val start = if (byPath) target else File(v.root, "Download").path
        if (byPath) downloads.settings.setBaseFolder(target)
        Toast.makeText(activity, R.string.folder_pick_hint, Toast.LENGTH_LONG).show()
        activity.pickFolder(DocIds.forPath(downloads.storage.volumes(), start)) { uri ->
            if (uri != null) useGrantedFolder(activity, uri)
        }
    }

    private fun pickAnywhere(activity: MainActivity) {
        activity.pickFolder(null) { uri -> if (uri != null) useGrantedFolder(activity, uri) }
    }

    /** Keeps the grant and saves into that folder. */
    private fun useGrantedFolder(activity: Context, treeUri: android.net.Uri) {
        grantedLocation(activity, treeUri)?.let {
            Downloads.instance.settings.setBaseFolder(it)
            Downloads.instance.prepareFolders()
        }
    }

    /**
     * Keeps the grant for a folder the user picked and returns its location: its path when it has one,
     * else a SAF location. Null (after saying so) when XDM can't use it.
     */
    fun grantedLocation(activity: Context, treeUri: android.net.Uri): String? {
        val storage = Downloads.instance.storage
        storage.grants.take(treeUri)
        val tree = storage.grants.trees().firstOrNull { it.uri == treeUri }
        if (tree == null) {
            Toast.makeText(activity, R.string.folder_not_usable, Toast.LENGTH_SHORT).show()
            return null
        }
        return storage.pathOf(tree) ?: "${tree.uri}#"
    }
}

/** Short, readable names for locations: "SD card › Download/XDM". */
object LocationLabels {
    /**
     * Just the folder's own name ("Video" for `…/Download/XDM/Video`), short enough for a one-line
     * message; a storage's top folder is named by the storage ("SDCARD", "Internal shared storage").
     */
    fun name(context: Context, location: String): String {
        val volumes = Downloads.instance.storage.volumes()
        val volume: xdm.android.storage.Volume?
        val path: String
        if (location.startsWith("content:")) {
            val tree = location.substringBefore('#')
            val rel = location.substringAfter('#', "")
            val treeUri = android.net.Uri.parse(tree)
            // Other providers (the picker's Downloads, cloud drives) have opaque ids such as "12": ask the
            // provider for the folder's name.
            if (treeUri.authority != EXTERNAL_STORAGE) {
                return rel.trimEnd('/').substringAfterLast('/').ifEmpty { displayName(context, treeUri) ?: rel.ifEmpty { location } }
            }
            val docId = android.net.Uri.decode(tree.substringAfterLast('/'))
            volume = volumes.firstOrNull { it.docRoot == docId.substringBefore(':') }
            path = listOf(docId.substringAfter(':'), rel).filter { it.isNotEmpty() }.joinToString("/")
        } else {
            volume = xdm.android.storage.StorageVolumes.forPath(volumes, location)
            path = volume?.relative(location) ?: location
        }
        val name = path.trimEnd('/').substringAfterLast('/')
        return name.ifEmpty { volume?.label ?: location }
    }

    private const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"

    /** Display names asked of providers, by tree; folder lists draw them often. */
    private val names = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** The display name the provider gives a granted folder, or null if it won't say. */
    private fun displayName(context: Context, treeUri: android.net.Uri): String? =
        names[treeUri.toString()] ?: queryName(context, treeUri)?.also { names[treeUri.toString()] = it }

    private fun queryName(context: Context, treeUri: android.net.Uri): String? = runCatching {
        val doc = android.provider.DocumentsContract.buildDocumentUriUsingTree(
            treeUri, android.provider.DocumentsContract.getTreeDocumentId(treeUri),
        )
        context.contentResolver.query(doc, arrayOf(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()?.takeIf { it.isNotBlank() }

    fun of(context: Context, location: String): String {
        val storage = Downloads.instance.storage
        if (location.startsWith("content:")) {
            val tree = location.substringBefore('#')
            val rel = location.substringAfter('#', "")
            val treeUri = android.net.Uri.parse(tree)
            // The storage provider's ids are paths ("primary:Download/XDM"); others' are opaque (the
            // Downloads section's "msd:12"), so their folder is named by the provider.
            val name = if (treeUri.authority == EXTERNAL_STORAGE) android.net.Uri.decode(tree.substringAfterLast('/')).substringAfter(':')
            else displayName(context, treeUri) ?: android.net.Uri.decode(tree.substringAfterLast('/'))
            return listOf(name, rel).filter { it.isNotEmpty() }.joinToString("/")
        }
        val v = xdm.android.storage.StorageVolumes.forPath(storage.volumes(), location) ?: return location
        return v.label + " › " + v.relative(location)
    }
}
