/*
 *  Copyright (C) 2004-2025 Savoir-faire Linux Inc.
 *
 *  This program is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package cx.ring.utils

import android.app.Activity
import android.app.PendingIntent
import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Resources
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.core.os.BundleCompat
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.util.Log
import cx.ring.BuildConfig
import cx.ring.client.HomeActivity
import net.jami.utils.FileUtils
import java.io.File
import java.lang.IllegalArgumentException
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.contract
import androidx.core.net.toUri

/**
 * This class distributes content uri used to pass along data in the app
 */
object ContentUri {
    private val TAG = ContentUri::class.simpleName!!
    const val AUTHORITY = BuildConfig.APPLICATION_ID
    const val AUTHORITY_FILES = "$AUTHORITY.file_provider"
    const val SCHEME_TV = "jamitv"
    const val PATH_TV_HOME = "home"
    const val PATH_TV_CONVERSATION = "conversation"
    private val AUTHORITY_URI = "content://$AUTHORITY".toUri()
    const val AUTHORITY_URL = "link.jami.net"

    val CONVERSATION_CONTENT_URI: Uri = Uri.withAppendedPath(AUTHORITY_URI, "conversation")
    val ACCOUNTS_CONTENT_URI: Uri = Uri.withAppendedPath(AUTHORITY_URI, "accounts")
    val CONTACT_CONTENT_URI: Uri = Uri.withAppendedPath(AUTHORITY_URI, "contact")

    fun immutable(flags: Int = 0): Int = PendingIntent.FLAG_IMMUTABLE or flags
    fun mutable(flags: Int = 0): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            PendingIntent.FLAG_MUTABLE or flags else flags

    fun getUriForResource(resources: Resources, resourceId: Int): Uri = Uri.Builder()
        .scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
        .authority(resources.getResourcePackageName(resourceId))
        .appendPath(resources.getResourceTypeName(resourceId))
        .appendPath(resources.getResourceEntryName(resourceId))
        .build()


    @OptIn(ExperimentalContracts::class)
    inline fun Uri?.isJamiLink(): Boolean {
        contract {
            returns(true) implies (this@isJamiLink != null)
        }
        return this != null && (scheme == "https" || scheme == "http")
                && authority == AUTHORITY_URL
    }

    fun Uri.toJamiLink(): String? = lastPathSegment

    /**
     * The following is a workaround used to mitigate getUriForFile exceptions
     * on Huawei devices taken from stackoverflow
     * https://stackoverflow.com/a/41309223
     */
    private const val HUAWEI_MANUFACTURER = "Huawei"
    fun getUriForFile(context: Context, file: File, displayName: String? = null, authority: String = AUTHORITY_FILES): Uri {
        return try {
            if (displayName == null)
                FileProvider.getUriForFile(context, authority, file)
            else
                FileProvider.getUriForFile(context, authority, file, displayName)
        } catch (e: IllegalArgumentException) {
            if (HUAWEI_MANUFACTURER.equals(Build.MANUFACTURER, ignoreCase = true)) {
                Log.w(TAG, "ANR Risk -- Copying the file the location cache to avoid Huawei 'external-files-path' bug for N+ devices", e)
                // Note: Periodically clear this cache
                val cacheFolder = File(context.cacheDir, HUAWEI_MANUFACTURER)
                val cacheLocation = File(cacheFolder, file.name)
                if (FileUtils.copyFile(file, cacheLocation)) {
                    Log.i(TAG, "Completed Android N+ Huawei file copy. Attempting to return the cached file")
                    return if (displayName == null)
                        FileProvider.getUriForFile(context, authority, cacheLocation)
                    else
                        FileProvider.getUriForFile(context, authority, cacheLocation, displayName)
                }
                Log.e(TAG, "Failed to copy the Huawei file. Re-throwing exception")
                throw IllegalArgumentException("Huawei devices are unsupported for Android N")
            } else {
                throw e
            }
        }
    }

    data class ShareItem(val type: String, val data: Uri? = null, val text: CharSequence? = null)

    private fun Uri?.isContentUri(): Boolean =
        this != null && scheme == ContentResolver.SCHEME_CONTENT

    fun Activity.canReadSharedUri(uri: Uri?): Boolean {
        if (!uri.isContentUri()) return false
        val checkedUri = uri!!
        val myUid = Process.myUid()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val senderUid = launchedFromUid
            if (senderUid == myUid) return true
            if (senderUid > 0 &&
                checkContentUriPermissionFull(
                    checkedUri, -1, senderUid, Intent.FLAG_GRANT_READ_URI_PERMISSION
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return false
            }
        }
        if (checkUriPermission(
                checkedUri, Process.myPid(), myUid, Intent.FLAG_GRANT_READ_URI_PERMISSION
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            return true
        }
        val provider = checkedUri.authority?.let { packageManager.resolveContentProvider(it, 0) }
            ?: return false
        return provider.exported &&
            provider.readPermission == null &&
            provider.applicationInfo?.uid != myUid
    }

    fun sanitizeShareIntent(activity: Activity, rawIntent: Intent): Intent {
        val normalized = Intent(rawIntent)
        normalized.extras?.let { rawExtras ->
            for (key in arrayOf(Intent.EXTRA_TITLE, Intent.EXTRA_SUBJECT)) {
                if (rawExtras.containsKey(key)) {
                    val text = rawExtras.getCharSequence(key)?.toString()
                    if (text != null) normalized.putExtra(key, text) else normalized.removeExtra(key)
                }
            }
            if (rawExtras.containsKey(Intent.EXTRA_TEXT)) {
                when (val rawText = rawExtras.get(Intent.EXTRA_TEXT)) {
                    is String -> Unit
                    is CharSequence -> normalized.putExtra(Intent.EXTRA_TEXT, rawText.toString())
                    is ArrayList<*> -> normalized.putStringArrayListExtra(
                        Intent.EXTRA_TEXT,
                        ArrayList(rawText.mapNotNull { (it as? CharSequence)?.toString() })
                    )
                    else -> normalized.removeExtra(Intent.EXTRA_TEXT)
                }
            }
            if (rawExtras.containsKey(Intent.EXTRA_STREAM)) {
                if (normalized.action == Intent.ACTION_SEND_MULTIPLE) {
                    val validStreams = BundleCompat.getParcelableArrayList(
                        rawExtras, Intent.EXTRA_STREAM, Uri::class.java
                    )?.filterTo(ArrayList()) { activity.canReadSharedUri(it) }
                    if (validStreams.isNullOrEmpty()) {
                        normalized.removeExtra(Intent.EXTRA_STREAM)
                    } else {
                        normalized.putParcelableArrayListExtra(Intent.EXTRA_STREAM, validStreams)
                    }
                } else {
                    val streamUri = rawExtras.getUri(Intent.EXTRA_STREAM)
                    if (!activity.canReadSharedUri(streamUri)) {
                        normalized.removeExtra(Intent.EXTRA_STREAM)
                    }
                }
            }
        }
        if (normalized.data != null && !activity.canReadSharedUri(normalized.data)) {
            normalized.setDataAndType(null, normalized.type)
        }
        var hasGrantedUri = normalized.data != null || normalized.hasExtra(Intent.EXTRA_STREAM)
        normalized.clipData?.let { clips ->
            val kept = ArrayList<ClipData.Item>(clips.itemCount)
            for (i in 0 until clips.itemCount) {
                val clip = clips.getItemAt(i) ?: continue
                val clipUri = clip.uri
                if (clipUri != null) {
                    if (activity.canReadSharedUri(clipUri)) {
                        hasGrantedUri = true
                        kept.add(ClipData.Item(clip.text?.toString(), clip.htmlText, null, clipUri))
                    }
                } else if (clip.text != null) {
                    kept.add(ClipData.Item(clip.text.toString(), clip.htmlText))
                }
            }
            if (kept.isEmpty()) {
                normalized.clipData = null
            } else {
                val mimeTypes = (0 until clips.description.mimeTypeCount)
                    .map { clips.description.getMimeType(it) }
                    .toTypedArray()
                val rebuilt = ClipData(clips.description.label?.toString(), mimeTypes, kept[0])
                for (i in 1 until kept.size) {
                    rebuilt.addItem(kept[i])
                }
                normalized.clipData = rebuilt
            }
        }
        if (!hasGrantedUri) {
            normalized.removeFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return HomeActivity.shareIntentSanitizer.sanitizeByFiltering(normalized)
    }

    fun getShareItems(context: Context, intent: Intent): List<ShareItem> {
        val mediaList = mutableListOf<ShareItem>()
        val seenUris = HashSet<Uri>()
        val type = intent.type ?: ""
        val textType = if (type.startsWith("text/")) type else "text/plain"
        val cr = context.contentResolver

        fun resolveMimeType(uri: Uri, fallback: String = type): String =
            (cr.getType(uri) ?: fallback)
                .ifEmpty { AndroidFileUtils.getMimeType(uri.toString()) }

        val intentUri = intent.data
        if (intentUri.isContentUri() && seenUris.add(intentUri!!)) {
            mediaList.add(ShareItem(resolveMimeType(intentUri), intentUri))
        }
        intent.clipData?.let { clips ->
            for (i in 0 until clips.itemCount) {
                val clip = clips.getItemAt(i) ?: continue
                val clipUri = clip.uri
                if (clipUri != null) {
                    if (clipUri.isContentUri() && seenUris.add(clipUri)) {
                        val mimeType = resolveMimeType(clipUri, clip.intent?.type ?: type)
                        mediaList.add(ShareItem(mimeType, clipUri, clip.text))
                    }
                } else if (!clip.text.isNullOrEmpty()) {
                    val clipType = clip.intent?.type?.takeIf { it.startsWith("text/") } ?: textType
                    mediaList.add(ShareItem(clipType, text = clip.text))
                }
            }
        }
        intent.extras?.let { extras ->
            if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
                BundleCompat.getParcelableArrayList(extras, Intent.EXTRA_STREAM, Uri::class.java)
                    ?.forEach { streamUri ->
                        if (streamUri.isContentUri() && seenUris.add(streamUri)) {
                            mediaList.add(ShareItem(resolveMimeType(streamUri), streamUri))
                        }
                    }
            } else {
                val streamUri = extras.getUri(Intent.EXTRA_STREAM)
                if (streamUri.isContentUri() && seenUris.add(streamUri!!)) {
                    mediaList.add(ShareItem(resolveMimeType(streamUri), streamUri))
                }
            }
        }
        if (mediaList.isEmpty() && intent.hasExtra(Intent.EXTRA_TEXT)) {
            val multiTexts = if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
                intent.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT)
            } else null
            if (!multiTexts.isNullOrEmpty()) {
                multiTexts.forEach { text ->
                    if (text.isNotEmpty()) mediaList.add(ShareItem(textType, text = text))
                }
            } else {
                intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotEmpty() }?.let { extraText ->
                    mediaList.add(ShareItem(textType, text = extraText))
                }
            }
        }
        return mediaList
    }

    fun Intent.getShareItems(context: Context): List<ShareItem> = getShareItems(context, this)

    fun Bundle.getBitmap(key: String): Bitmap? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            getParcelable(key, Bitmap::class.java)
        else @Suppress("DEPRECATION") getParcelable(key) as? Bitmap?

    fun Bundle.getUri(key: String): Uri? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) getParcelable(key, Uri::class.java)
        else @Suppress("DEPRECATION") getParcelable(key) as? Uri?
}