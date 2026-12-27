package site.webbing.audiorec

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val RECORDING_DIRECTORY = "recordings"
private const val PUBLIC_MUSIC_SUBDIR = "imaRec"
private const val TAG = "RecordingFileManager"

/**
 * 录音文件元数据。
 *
 * - 新版统一命名格式：`yy-MM-dd_HHmm-HHmm_备注或分类.m4a`（归属文件夹 ID 由 [RecordingMetadataStore] 持久化记录）
 * - 旧版兼容格式：`REC_yyyyMMdd_HHmmss[_label][_f<folderId>].m4a`
 *
 * [contentUri] 非空表示该文件通过 Android 10+ MediaStore 保存在手机公共目录 `Music/imaRec/`（手机只存 1 份，便于 Syncthing 同步）。
 * [noteLabel] 为用户手动填写的备注或地点标注，未填自定义备注时为空字符串。
 */
data class RecordingFile(
    val name: String,
    val path: String,
    val lastModifiedMillis: Long,
    val sizeBytes: Long,
    val folderId: String = "",
    val contentUri: String? = null,
    val noteLabel: String = "",
)

class RecordingFileManager(private val context: Context) {
    private val tempFileNameFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
    private val metadataStore = RecordingMetadataStore.get(context)

    /**
     * 在应用私有录音目录创建正在录制的临时 `.m4a` 文件。
     * 录音结束后通过 [finalizeRecordingFile] 按「起止时间 + 备注/分类」统一命名并发布到 `Music/imaRec/`。
     */
    fun createRecordingFile(folderId: String = "", locationLabel: String = ""): File {
        val directory = recordingsDirectory()
        if (!directory.exists()) {
            directory.mkdirs()
        }
        val base = "REC_${tempFileNameFormat.format(Date())}"
        val cleanLabel = sanitizeLocationLabel(locationLabel)
        val withLabel = if (cleanLabel.isEmpty()) base else "${base}_$cleanLabel"
        val name = if (folderId.isBlank()) "$withLabel.m4a" else "${withLabel}_f$folderId.m4a"
        return File(directory, name)
    }

    /**
     * 把旧格式临时文件名中嵌入的文件夹 ID 重写为 [newFolderId] 并 rename 磁盘文件。
     */
    fun retagFolderId(file: File, newFolderId: String): File {
        if (!file.exists()) return file
        val oldName = file.name
        if (!oldName.endsWith(".m4a", ignoreCase = true)) return file
        val stem = oldName.removeSuffix(".m4a")
        val idx = stem.lastIndexOf("_f")
        val base = if (idx >= 0) stem.substring(0, idx) else stem
        val newName = if (newFolderId.isBlank()) "$base.m4a" else "${base}_f$newFolderId.m4a"
        if (newName == oldName) return file
        val target = File(file.parentFile, newName)
        return if (file.renameTo(target)) target else file
    }

    /**
     * 录音段结束落盘：按三端统一规则 `yy-MM-dd_HHmm-HHmm_备注或分类.m4a` 命名，
     * 开启公共目录存储时原子移入 `Music/imaRec/` 并删除私有临时文件，同时登记元数据。
     */
    fun finalizeRecordingFile(
        tempFile: File,
        startTimeMs: Long,
        endTimeMs: Long,
        folderId: String,
        folderName: String,
        initialNote: String = "",
        saveToPublicMusic: Boolean = true,
    ): RecordingFile {
        val safeEndMs = endTimeMs.coerceAtLeast(startTimeMs)
        val safeStartMs = if (startTimeMs > 0L) startTimeMs else safeEndMs
        val cleanNote = sanitizeNote(initialNote)
        val fallbackFolder = folderName.ifBlank { resolveFolderNameById(folderId) }.ifBlank { DEFAULT_FOLDER_LABEL }
        val baseName = buildUnifiedBaseName(
            startMs = safeStartMs,
            endMs = safeEndMs,
            note = cleanNote,
            fallbackFolderName = fallbackFolder,
        )
        val desiredName = ensureUniqueFileName("$baseName.m4a", excludeName = tempFile.name)

        if (saveToPublicMusic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val published = publishToPublicMusicWithName(
                tempFile = tempFile,
                desiredName = desiredName,
                folderId = folderId,
                folderName = fallbackFolder,
                customNote = cleanNote,
                endTimeMs = safeEndMs,
            )
            if (published != null) {
                return published
            }
        }

        val target = File(tempFile.parentFile, desiredName)
        val finalFile = if (tempFile.name != desiredName && !target.exists() && tempFile.renameTo(target)) {
            target
        } else {
            tempFile
        }
        metadataStore.put(
            fileName = finalFile.name,
            folderId = folderId,
            folderName = fallbackFolder,
            hasCustomNote = cleanNote.isNotBlank(),
        )
        return RecordingFile(
            name = finalFile.name,
            path = finalFile.absolutePath,
            lastModifiedMillis = finalFile.lastModified().takeIf { it > 0L } ?: safeEndMs,
            sizeBytes = finalFile.length(),
            folderId = folderId,
            contentUri = null,
            noteLabel = cleanNote,
        )
    }

    /**
     * 兼容旧入口：将临时文件按原文件名移入公共目录 `Music/imaRec/`。
     */
    fun publishToPublicMusic(tempFile: File): File {
        if (!tempFile.exists() || tempFile.length() <= 0L) return tempFile
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return tempFile
        val published = publishToPublicMusicWithName(
            tempFile = tempFile,
            desiredName = tempFile.name,
            folderId = parseFolderIdFromName(tempFile.name),
            folderName = "",
            customNote = parseLegacyNoteLabelFromName(tempFile.name),
            endTimeMs = tempFile.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis(),
        )
        return if (published != null && !published.path.startsWith("content://")) {
            File(published.path)
        } else {
            tempFile
        }
    }

    private fun publishToPublicMusicWithName(
        tempFile: File,
        desiredName: String,
        folderId: String,
        folderName: String,
        customNote: String,
        endTimeMs: Long,
    ): RecordingFile? {
        if (!tempFile.exists() || tempFile.length() <= 0L) return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null

        val resolver = context.contentResolver
        val relativePath = "${Environment.DIRECTORY_MUSIC}/$PUBLIC_MUSIC_SUBDIR"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, desiredName)
            put(MediaStore.MediaColumns.MIME_TYPE, "audio/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val uri = try {
            resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
        } catch (e: Exception) {
            Log.e(TAG, "publishToPublicMusic insert failed", e)
            null
        } ?: return null

        return try {
            var copiedBytes = 0L
            resolver.openOutputStream(uri)?.use { out ->
                tempFile.inputStream().use { input ->
                    copiedBytes = input.copyTo(out, 64 * 1024)
                }
            } ?: throw IllegalStateException("openOutputStream returned null")

            if (copiedBytes <= 0L) {
                throw IllegalStateException("copiedBytes=0")
            }

            val doneValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, doneValues, null, null)

            val (actualName, publicPath) = queryMediaStoreInfo(uri)
            val resolvedName = actualName?.takeIf { it.isNotBlank() } ?: desiredName
            val deleted = tempFile.delete()
            Log.d(TAG, "publishToPublicMusic ok: uri=$uri name=$resolvedName path=$publicPath bytes=$copiedBytes deletedTemp=$deleted")

            metadataStore.put(
                fileName = resolvedName,
                folderId = folderId,
                folderName = folderName,
                hasCustomNote = customNote.isNotBlank(),
            )

            RecordingFile(
                name = resolvedName,
                path = publicPath?.takeIf { it.isNotBlank() } ?: uri.toString(),
                lastModifiedMillis = endTimeMs,
                sizeBytes = copiedBytes,
                folderId = folderId,
                contentUri = uri.toString(),
                noteLabel = customNote,
            )
        } catch (e: Exception) {
            Log.e(TAG, "publishToPublicMusic copy failed, rolling back uri=$uri", e)
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    /**
     * 列出当前已落盘的录音文件（合并公共目录 `Music/imaRec/` 与私有目录遗留录音，按修改时间倒序）。
     */
    fun listRecordings(folderId: String? = null): List<RecordingFile> {
        val activeRecordingPath = when (val status = RecordingStateStore.status.value) {
            is RecordingStatus.Recording -> status.file.absolutePath
            is RecordingStatus.Paused -> status.file.absolutePath
            is RecordingStatus.Monitoring -> null
            RecordingStatus.Idle -> null
        }

        val merged = ArrayList<RecordingFile>()
        val seenNames = HashSet<String>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            for (rec in listPublicMusicRecordings()) {
                if (rec.path == activeRecordingPath) continue
                if (seenNames.add(rec.name)) {
                    merged.add(rec)
                }
            }
        }

        val directory = recordingsDirectory()
        if (directory.exists()) {
            directory
                .listFiles { file -> file.isFile && file.extension.equals("m4a", ignoreCase = true) }
                .orEmpty()
                .filter { it.absolutePath != activeRecordingPath }
                .forEach { file ->
                    if (seenNames.add(file.name)) {
                        merged.add(file.toRecordingFile())
                    }
                }
        }

        return merged
            .sortedByDescending { it.lastModifiedMillis }
            .filter { rec ->
                when (folderId) {
                    null -> true
                    "" -> rec.folderId.isBlank()
                    else -> rec.folderId == folderId
                }
            }
    }

    /** 删除单条录音（自动适配 MediaStore 公共文件与私有文件）。 */
    fun deleteRecording(recording: RecordingFile): Boolean {
        val uriStr = recording.contentUri
        val deleted = if (!uriStr.isNullOrBlank()) {
            val mediaDeleted = runCatching {
                context.contentResolver.delete(Uri.parse(uriStr), null, null) > 0
            }.getOrDefault(false)
            if (mediaDeleted) {
                true
            } else {
                val file = File(recording.path)
                file.exists() && file.delete()
            }
        } else {
            val file = File(recording.path)
            file.exists() && file.delete()
        }
        if (deleted) {
            metadataStore.remove(recording.name)
        }
        return deleted
    }

    /** 删除指定文件夹下的全部已落盘录音文件。 */
    fun deleteRecordings(folderId: String): List<RecordingFile> {
        val targets = listRecordings(folderId)
        val deleted = mutableListOf<RecordingFile>()
        for (rec in targets) {
            if (deleteRecording(rec)) {
                deleted.add(rec)
            }
        }
        return deleted
    }

    /**
     * 为指定录音添加或修改备注（同步保持三端统一格式 `yy-MM-dd_HHmm-HHmm_备注或分类.m4a`，
     * 并兼容旧版 `REC_...` 格式）。传空串则恢复为默认分类名/无备注。
     */
    fun updateNoteLabel(
        recording: RecordingFile,
        newNote: String,
        fallbackFolderName: String = "",
    ): RecordingFile? {
        val meta = metadataStore.get(recording.name)
        val effectiveFolderId = recording.folderId.ifBlank { meta?.folderId.orEmpty() }
        val effectiveFallbackFolder = fallbackFolderName
            .ifBlank { meta?.folderName.orEmpty() }
            .ifBlank { resolveFolderNameById(effectiveFolderId) }
            .ifBlank { DEFAULT_FOLDER_LABEL }

        val cleanNote = sanitizeNote(newNote)
        val candidateName = buildRenamedFileName(recording.name, cleanNote, effectiveFallbackFolder)
        if (candidateName == recording.name) {
            metadataStore.put(
                fileName = recording.name,
                folderId = effectiveFolderId,
                folderName = effectiveFallbackFolder,
                hasCustomNote = cleanNote.isNotBlank(),
            )
            return recording.copy(noteLabel = cleanNote)
        }

        val uniqueName = ensureUniqueFileName(candidateName, excludeName = recording.name)
        if (uniqueName == recording.name) {
            metadataStore.put(
                fileName = recording.name,
                folderId = effectiveFolderId,
                folderName = effectiveFallbackFolder,
                hasCustomNote = cleanNote.isNotBlank(),
            )
            return recording.copy(noteLabel = cleanNote)
        }

        val uriStr = recording.contentUri
        if (!uriStr.isNullOrBlank() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val uri = Uri.parse(uriStr)
            return try {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, uniqueName)
                }
                val rows = context.contentResolver.update(uri, values, null, null)
                if (rows <= 0) return null
                val (actualName, updatedPath) = queryMediaStoreInfo(uri)
                val resolvedName = actualName?.takeIf { it.isNotBlank() } ?: uniqueName
                metadataStore.rename(
                    oldName = recording.name,
                    newName = resolvedName,
                    hasCustomNote = cleanNote.isNotBlank(),
                    fallbackFolderId = effectiveFolderId,
                    fallbackFolderName = effectiveFallbackFolder,
                )
                recording.copy(
                    name = resolvedName,
                    path = updatedPath?.takeIf { it.isNotBlank() } ?: recording.path,
                    noteLabel = cleanNote,
                )
            } catch (e: Exception) {
                Log.e(TAG, "updateNoteLabel via MediaStore failed", e)
                null
            }
        }

        val oldFile = File(recording.path)
        if (!oldFile.exists()) return null
        val target = File(oldFile.parentFile, uniqueName)
        if (target.exists()) return null
        return if (oldFile.renameTo(target)) {
            metadataStore.rename(
                oldName = recording.name,
                newName = target.name,
                hasCustomNote = cleanNote.isNotBlank(),
                fallbackFolderId = effectiveFolderId,
                fallbackFolderName = effectiveFallbackFolder,
            )
            recording.copy(
                name = target.name,
                path = target.absolutePath,
                noteLabel = cleanNote,
            )
        } else {
            null
        }
    }

    /** 打开录音输入流（同时支持 MediaStore 公共文件与私有文件）。 */
    fun openInputStream(recording: RecordingFile): InputStream? {
        val uriStr = recording.contentUri
        if (!uriStr.isNullOrBlank()) {
            val stream = runCatching {
                context.contentResolver.openInputStream(Uri.parse(uriStr))
            }.getOrNull()
            if (stream != null) return stream
        }
        val file = File(recording.path)
        return if (file.exists() && file.canRead()) file.inputStream() else null
    }

    /**
     * 获取可供上传/转写读取的本地 [File]：
     * - 若路径可直接读取且文件名一致则直接返回；
     * - 否则从 [RecordingFile.contentUri] 复制到应用缓存目录供上传器读取（保持最新统一文件名）。
     */
    fun resolveReadableFileForUpload(recording: RecordingFile): File? {
        val direct = File(recording.path)
        if (direct.exists() && direct.isFile && direct.canRead() && direct.length() > 0L &&
            direct.name == recording.name
        ) {
            return direct
        }
        val uriStr = recording.contentUri ?: return null
        return try {
            val tmpDir = File(context.cacheDir, "upload_tmp").apply { mkdirs() }
            val tmpFile = File(tmpDir, recording.name)
            context.contentResolver.openInputStream(Uri.parse(uriStr))?.use { input ->
                tmpFile.outputStream().use { out ->
                    input.copyTo(out, 64 * 1024)
                }
            } ?: return null
            tmpFile.takeIf { it.exists() && it.length() > 0L }
        } catch (e: Exception) {
            Log.e(TAG, "resolveReadableFileForUpload failed", e)
            null
        }
    }

    private fun ensureUniqueFileName(desiredName: String, excludeName: String? = null): String {
        val existing = collectExistingFileNames()
        if (excludeName != null) existing.remove(excludeName)
        if (desiredName !in existing) return desiredName

        val stem = desiredName.removeSuffix(".m4a")
        var seq = 2
        while (seq < 1000) {
            val candidate = "${stem}_$seq.m4a"
            if (candidate !in existing) return candidate
            seq++
        }
        return "${stem}_${System.currentTimeMillis() % 10000}.m4a"
    }

    private fun collectExistingFileNames(): MutableSet<String> {
        val names = HashSet<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
            val args = arrayOf("${Environment.DIRECTORY_MUSIC}/$PUBLIC_MUSIC_SUBDIR%")
            try {
                context.contentResolver.query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                    selection,
                    args,
                    null,
                )?.use { cursor ->
                    val nameCol = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    if (nameCol >= 0) {
                        while (cursor.moveToNext()) {
                            cursor.getString(nameCol)?.takeIf { it.isNotBlank() }?.let { names.add(it) }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        val dir = recordingsDirectory()
        if (dir.exists()) {
            dir.listFiles()?.forEach { file ->
                if (file.isFile) names.add(file.name)
            }
        }
        return names
    }

    private fun listPublicMusicRecordings(): List<RecordingFile> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyList()
        val result = ArrayList<RecordingFile>()
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.SIZE,
        )
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.IS_PENDING} = 0"
        val args = arrayOf("${Environment.DIRECTORY_MUSIC}/$PUBLIC_MUSIC_SUBDIR%")
        val sortOrder = "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"

        try {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                args,
                sortOrder,
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val dataCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                val modCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)

                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameCol).orEmpty()
                    if (!name.endsWith(".m4a", ignoreCase = true)) continue
                    val size = cursor.getLong(sizeCol)
                    if (size <= 0L) continue
                    val id = cursor.getLong(idCol)
                    val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                    val dataPath = if (dataCol >= 0) cursor.getString(dataCol).orEmpty() else ""
                    val modMs = cursor.getLong(modCol) * 1000L
                    result.add(
                        buildRecordingFile(
                            name = name,
                            path = dataPath.ifBlank { uri.toString() },
                            lastModifiedMillis = modMs,
                            sizeBytes = size,
                            contentUri = uri.toString(),
                        ),
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "listPublicMusicRecordings failed", e)
        }
        return result
    }

    private fun queryMediaStoreInfo(uri: Uri): Pair<String?, String?> {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.DATA),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameCol = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    val dataCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                    val name = if (nameCol >= 0) cursor.getString(nameCol) else null
                    val path = if (dataCol >= 0) cursor.getString(dataCol) else null
                    name to path
                } else {
                    null to null
                }
            } ?: (null to null)
        } catch (_: Exception) {
            null to null
        }
    }

    private fun File.toRecordingFile(): RecordingFile =
        buildRecordingFile(
            name = name,
            path = absolutePath,
            lastModifiedMillis = lastModified(),
            sizeBytes = length(),
            contentUri = null,
        )

    private fun buildRecordingFile(
        name: String,
        path: String,
        lastModifiedMillis: Long,
        sizeBytes: Long,
        contentUri: String?,
    ): RecordingFile {
        val meta = metadataStore.get(name)
        val folderId = meta?.folderId ?: parseFolderIdFromName(name)
        val noteLabel = resolveNoteLabel(name, meta)
        return RecordingFile(
            name = name,
            path = path,
            lastModifiedMillis = lastModifiedMillis,
            sizeBytes = sizeBytes,
            folderId = folderId,
            contentUri = contentUri,
            noteLabel = noteLabel,
        )
    }

    private fun resolveNoteLabel(name: String, meta: RecordingMeta?): String {
        val stem = name.removeSuffix(".m4a")
        val unifiedMatch = UNIFIED_STEM_REGEX.matchEntire(stem)
        if (unifiedMatch != null) {
            val suffix = unifiedMatch.groupValues[2].trim()
            if (meta != null) {
                return if (meta.hasCustomNote) suffix else ""
            }
            // 无元数据时（如清理数据后恢复）：若后缀是已知文件夹名或默认「日常」，视作无自定义备注
            val knownFolderNames = buildKnownFolderNames()
            return if (suffix == DEFAULT_FOLDER_LABEL || suffix in knownFolderNames) "" else suffix
        }
        return parseLegacyNoteLabelFromName(name)
    }

    private fun buildKnownFolderNames(): Set<String> {
        val cfg = ImaSettings.get(context).config.value
        val set = HashSet<String>()
        cfg.activeFolders.forEach { if (it.name.isNotBlank()) set.add(sanitizeNote(it.name)) }
        cfg.allFolders.forEach { if (it.name.isNotBlank()) set.add(sanitizeNote(it.name)) }
        if (cfg.inspirationFolderName.isNotBlank()) set.add(sanitizeNote(cfg.inspirationFolderName))
        return set
    }

    private fun resolveFolderNameById(folderId: String): String {
        if (folderId.isBlank()) return ""
        val cfg = ImaSettings.get(context).config.value
        if (folderId == cfg.inspirationFolderId && cfg.inspirationFolderName.isNotBlank()) {
            return cfg.inspirationFolderName
        }
        return cfg.activeFolders.firstOrNull { it.id == folderId }?.name
            ?: cfg.allFolders.firstOrNull { it.id == folderId }?.name
            ?: ""
    }

    private fun recordingsDirectory(): File {
        val musicDirectory = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir
        return File(musicDirectory, RECORDING_DIRECTORY)
    }

    companion object {
        const val DEFAULT_FOLDER_LABEL = "日常"
        private const val MAX_NOTE_LENGTH = 40
        private val REC_STEM_REGEX = Regex("^REC_(\\d{8}_\\d{6})(?:_(.+))?$")
        /** 三端统一格式：`yy-MM-dd_HHmm-HHmm_<备注或分类>`（含可选 `_2` 重名序号）。 */
        val UNIFIED_STEM_REGEX = Regex("^(\\d{2}-\\d{2}-\\d{2}_\\d{4}-\\d{4})_(.+)$")

        /** 构造三端统一基础名（不含 `.m4a` 后缀）：`yy-MM-dd_HHmm-HHmm_备注或日常`。 */
        fun buildUnifiedBaseName(
            startMs: Long,
            endMs: Long,
            note: String,
            fallbackFolderName: String,
        ): String {
            val safeEnd = endMs.coerceAtLeast(startMs)
            val dateStr = SimpleDateFormat("yy-MM-dd", Locale.US).format(Date(startMs))
            val startHm = SimpleDateFormat("HHmm", Locale.US).format(Date(startMs))
            val endHm = SimpleDateFormat("HHmm", Locale.US).format(Date(safeEnd))
            val cleanNote = sanitizeNote(note)
            val suffix = cleanNote.ifBlank {
                sanitizeNote(fallbackFolderName).ifBlank { DEFAULT_FOLDER_LABEL }
            }
            return "${dateStr}_${startHm}-${endHm}_$suffix"
        }

        /** 预览修改备注后的新名称（不含 `.m4a`），供弹窗实时展示。 */
        fun previewRenamedStem(
            oldName: String,
            newNote: String,
            fallbackFolderName: String = DEFAULT_FOLDER_LABEL,
        ): String = buildRenamedFileName(oldName, newNote, fallbackFolderName).removeSuffix(".m4a")

        /** 从旧格式文件名中解析归属的文件夹 ID。 */
        fun parseFolderIdFromName(name: String): String {
            if (!name.endsWith(".m4a", ignoreCase = true)) return ""
            val stem = name.removeSuffix(".m4a")
            if (UNIFIED_STEM_REGEX.matches(stem)) return ""
            val idx = stem.lastIndexOf("_f")
            if (idx < 0) return ""
            return stem.substring(idx + 2)
        }

        /** 从旧格式文件名 `REC_yyyyMMdd_HHmmss_<备注>[_f<folderId>].m4a` 中提取用户备注/地点。 */
        fun parseLegacyNoteLabelFromName(name: String): String {
            if (!name.endsWith(".m4a", ignoreCase = true)) return ""
            val stem = name.removeSuffix(".m4a")
            val idx = stem.lastIndexOf("_f")
            val base = if (idx >= 0) stem.substring(0, idx) else stem
            val match = REC_STEM_REGEX.matchEntire(base) ?: return ""
            return match.groupValues.getOrNull(2).orEmpty().trim()
        }

        /** 按原文件名构造更新备注后的新文件名（支持新版统一格式与旧版 REC_ 格式）。 */
        fun buildRenamedFileName(
            oldName: String,
            newNote: String,
            fallbackFolderName: String = DEFAULT_FOLDER_LABEL,
        ): String {
            if (!oldName.endsWith(".m4a", ignoreCase = true)) return oldName
            val stem = oldName.removeSuffix(".m4a")

            val unifiedMatch = UNIFIED_STEM_REGEX.matchEntire(stem)
            if (unifiedMatch != null) {
                val timePrefix = unifiedMatch.groupValues[1]
                val cleanNote = sanitizeNote(newNote)
                val suffix = cleanNote.ifBlank {
                    sanitizeNote(fallbackFolderName).ifBlank { DEFAULT_FOLDER_LABEL }
                }
                return "${timePrefix}_${suffix}.m4a"
            }

            // 兼容旧版 REC_yyyyMMdd_HHmmss[_label][_f<folderId>].m4a
            val folderId = parseFolderIdFromName(oldName)
            val idx = stem.lastIndexOf("_f")
            val base = if (idx >= 0) stem.substring(0, idx) else stem
            val match = REC_STEM_REGEX.matchEntire(base)
            val prefix = if (match != null) "REC_${match.groupValues[1]}" else base
            val cleanNote = sanitizeLocationLabel(newNote)
            val withNote = if (cleanNote.isEmpty()) prefix else "${prefix}_$cleanNote"
            return if (folderId.isBlank()) "$withNote.m4a" else "${withNote}_f$folderId.m4a"
        }

        /**
         * 清洗三端统一文件名中的备注/分类文字：移除非法路径字符与空白，限制合理长度。
         */
        fun sanitizeNote(note: String): String {
            if (note.isBlank()) return ""
            val sb = StringBuilder()
            var lastUnderscore = false
            for (ch in note.trim()) {
                val allowed = ch in 'a'..'z' ||
                    ch in 'A'..'Z' ||
                    ch in '0'..'9' ||
                    ch == '-' ||
                    ch.code in 0x4E00..0x9FFF ||
                    ch.code in 0x3400..0x4DBF
                if (allowed) {
                    sb.append(ch)
                    lastUnderscore = false
                } else if (!lastUnderscore && sb.isNotEmpty()) {
                    sb.append('_')
                    lastUnderscore = true
                }
                if (sb.length >= MAX_NOTE_LENGTH) break
            }
            return sb.toString().trim('_')
        }

        /**
         * 清洗旧格式地点或用户备注（额外规避 `_f` 以免破坏旧版 folderId 解析）。
         */
        fun sanitizeLocationLabel(label: String): String {
            if (label.isBlank()) return ""
            val sanitized = buildString {
                label.forEach { ch ->
                    when {
                        ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' -> append(ch)
                        ch.code in 0x4E00..0x9FFF ||
                            ch.code in 0x3400..0x4DBF ||
                            ch.code in 0x3000..0x303F ||
                            ch.code in 0xFF00..0xFFEF -> append(ch)
                        else -> append('_')
                    }
                }
            }
            val noFolderSep = sanitized.replace("_f", "__")
            return noFolderSep.trim('_').take(MAX_NOTE_LENGTH)
        }
    }
}
