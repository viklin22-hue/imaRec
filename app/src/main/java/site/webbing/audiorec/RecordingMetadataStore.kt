package site.webbing.audiorec

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/**
 * 轻量本地录音元数据存储（文件名 -> 归属文件夹 ID / 文件夹名 / 是否自定义备注）。
 *
 * 引入三端统一命名格式 `yy-MM-dd_HHmm-HHmm_备注或分类.m4a` 后，文件名不再内嵌 `_f<folderId>`
 * 杂乱后缀，改由本存储持久化记录每条录音对应的知识库文件夹归属与备注标记；
 * 同时向下兼容旧版 `REC_..._f<folderId>.m4a` 文件名解析。
 */
data class RecordingMeta(
    val folderId: String = "",
    val folderName: String = "",
    val hasCustomNote: Boolean = false,
)

class RecordingMetadataStore private constructor(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val lock = Any()
    private val cache: MutableMap<String, RecordingMeta> = loadAll()

    fun put(
        fileName: String,
        folderId: String,
        folderName: String = "",
        hasCustomNote: Boolean = false,
    ) {
        if (fileName.isBlank()) return
        synchronized(lock) {
            cache[fileName] = RecordingMeta(
                folderId = folderId,
                folderName = folderName,
                hasCustomNote = hasCustomNote,
            )
            persistLocked()
        }
    }

    fun get(fileName: String): RecordingMeta? = synchronized(lock) { cache[fileName] }

    fun rename(
        oldName: String,
        newName: String,
        hasCustomNote: Boolean? = null,
        fallbackFolderId: String = "",
        fallbackFolderName: String = "",
    ) {
        if (oldName == newName || newName.isBlank()) return
        synchronized(lock) {
            val prev = cache.remove(oldName)
            cache[newName] = RecordingMeta(
                folderId = prev?.folderId ?: fallbackFolderId,
                folderName = prev?.folderName?.ifBlank { fallbackFolderName } ?: fallbackFolderName,
                hasCustomNote = hasCustomNote ?: prev?.hasCustomNote ?: false,
            )
            persistLocked()
        }
    }

    fun remove(fileName: String) {
        if (fileName.isBlank()) return
        synchronized(lock) {
            if (cache.remove(fileName) != null) {
                persistLocked()
            }
        }
    }

    private fun loadAll(): MutableMap<String, RecordingMeta> {
        val raw = prefs.getString(KEY_ENTRIES, null) ?: return mutableMapOf()
        return runCatching {
            val root = JSONObject(raw)
            val result = mutableMapOf<String, RecordingMeta>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val fileName = keys.next()
                val obj = root.optJSONObject(fileName) ?: continue
                result[fileName] = RecordingMeta(
                    folderId = obj.optString("folderId", ""),
                    folderName = obj.optString("folderName", ""),
                    hasCustomNote = obj.optBoolean("hasCustomNote", false),
                )
            }
            result
        }.getOrElse { mutableMapOf() }
    }

    private fun persistLocked() {
        val root = JSONObject()
        for ((name, meta) in cache) {
            root.put(
                name,
                JSONObject().apply {
                    put("folderId", meta.folderId)
                    put("folderName", meta.folderName)
                    put("hasCustomNote", meta.hasCustomNote)
                },
            )
        }
        prefs.edit().putString(KEY_ENTRIES, root.toString()).apply()
    }

    companion object {
        private const val PREFS_NAME = "recording_metadata_store"
        private const val KEY_ENTRIES = "entries_json"

        @Volatile
        private var instance: RecordingMetadataStore? = null

        fun get(context: Context): RecordingMetadataStore =
            instance ?: synchronized(this) {
                instance ?: RecordingMetadataStore(context.applicationContext).also { instance = it }
            }
    }
}
