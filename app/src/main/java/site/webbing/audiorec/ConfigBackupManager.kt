package site.webbing.audiorec

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import site.webbing.audiorec.segment.SegmentConfig
import site.webbing.audiorec.segment.SegmentSettings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 解析后的配置备份包，用于在正式覆盖前向用户展示摘要预览。
 */
data class ParsedConfigBackup(
    val schemaVersion: Int,
    val exportedAt: String,
    val includeSecrets: Boolean,
    val ima: ImaConfig?,
    val segment: SegmentConfig?,
    val geoTrigger: GeoTriggerConfig?,
    val calendarCapsule: CalendarCapsuleConfig?,
    val summaryLines: List<String>,
    val hasAnySecretValue: Boolean,
    val hadBackgroundServicesEnabled: Boolean,
)

/**
 * 全量配置导入导出管理器（JSON 格式，通过系统 SAF 文件选择器读写）。
 *
 * 覆盖 4 套配置：
 * - [ImaSettings]（IMA 凭证、知识库、文件夹 Tab、上传模式、转写引擎、上传等待秒数、隐私模式等）
 * - [SegmentSettings]（安静暂停、移动继续、暂停档位、时间段禁用录音）
 * - [GeoTriggerSettings]（地理围栏地点、半径、扫描间隔、离开停止）
 * - [CalendarCapsuleSettings]（闪念胶囊文件夹、锚点小时、扫描间隔）
 */
object ConfigBackupManager {
    private const val CURRENT_SCHEMA_VERSION = 1

    fun defaultBackupFileName(nowMillis: Long = System.currentTimeMillis()): String {
        val dateStr = SimpleDateFormat("yy-MM-dd", Locale.US).format(Date(nowMillis))
        return "imaRec_config_$dateStr.json"
    }

    /** 将本机全部配置导出为格式化 JSON 字符串。 */
    fun exportToJson(context: Context, includeSecrets: Boolean): String {
        val ima = ImaSettings.get(context).config.value
        val segment = SegmentSettings.get(context).config.value
        val geo = GeoTriggerSettings.get(context).config.value
        val capsule = CalendarCapsuleSettings.get(context).config.value

        val root = JSONObject().apply {
            put("app", "imaRec")
            put("schemaVersion", CURRENT_SCHEMA_VERSION)
            put("exportedAt", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
            put("includeSecrets", includeSecrets)

            put(
                "ima",
                JSONObject().apply {
                    put("enabled", ima.enabled)
                    put("clientId", ima.clientId)
                    put("apiKey", if (includeSecrets) ima.apiKey else "")
                    put("knowledgeBaseId", ima.knowledgeBaseId)
                    put("knowledgeBaseName", ima.knowledgeBaseName)
                    put("allFolders", encodeFolders(ima.allFolders))
                    put("activeFolders", encodeFolders(ima.activeFolders))
                    put("currentFolderId", ima.currentFolderId)
                    put("inspirationFolderId", ima.inspirationFolderId)
                    put("inspirationFolderName", ima.inspirationFolderName)
                    put("uploadMode", ima.uploadMode.key)
                    put("asrEngine", ima.asrEngine.key)
                    put("asrEndpoint", ima.asrEndpoint)
                    put("asrApiKey", if (includeSecrets) ima.asrApiKey else "")
                    put("asrModel", ima.asrModel)
                    put("doubaoWsUrl", ima.doubaoWsUrl)
                    put("doubaoResourceId", ima.doubaoResourceId)
                    put("doubaoAppId", ima.doubaoAppId)
                    put("doubaoAccessToken", if (includeSecrets) ima.doubaoAccessToken else "")
                    put("saveToPublicMusic", ima.saveToPublicMusic)
                    put("privacyMode", ima.privacyMode)
                    put("uploadDelaySeconds", ima.uploadDelaySeconds)
                },
            )

            put(
                "segment",
                JSONObject().apply {
                    put("silencePauseEnabled", segment.silencePauseEnabled)
                    put("silenceThresholdDb", segment.silenceThresholdDb)
                    put("silenceSustainMinutes", segment.silenceSustainMinutes)
                    put("stepStartEnabled", segment.stepStartEnabled)
                    put("stepStartThreshold", segment.stepStartThreshold)
                    put("dbCalibrationOffset", segment.dbCalibrationOffset)
                    put("stopAtEnabled", segment.stopAtEnabled)
                    put("stopAtHour", segment.stopAtHour)
                    put("stopAtMinute", segment.stopAtMinute)
                    put("quietEndHour", segment.quietEndHour)
                    put("quietEndMinute", segment.quietEndMinute)
                    put("pauseMinutesX", segment.pauseMinutesX)
                    put("pauseMinutesY", segment.pauseMinutesY)
                    put("pauseMinutesZ", segment.pauseMinutesZ)
                },
            )

            put(
                "geoTrigger",
                JSONObject().apply {
                    put("enabled", geo.enabled)
                    put("scanIntervalMinutes", geo.scanIntervalMinutes)
                    put("radiusMeters", geo.radiusMeters)
                    put("leaveToStop", geo.leaveToStop)
                    put(
                        "locations",
                        JSONArray().apply {
                            geo.locations.forEach { loc ->
                                put(
                                    JSONObject().apply {
                                        put("id", loc.id)
                                        put("label", loc.label)
                                        put("latitude", loc.latitude)
                                        put("longitude", loc.longitude)
                                        put("source", loc.source)
                                    },
                                )
                            }
                        },
                    )
                },
            )

            put(
                "calendarCapsule",
                JSONObject().apply {
                    put("enabled", capsule.enabled)
                    put("targetFolderId", capsule.targetFolderId)
                    put("targetFolderName", capsule.targetFolderName)
                    put("anchorHour", capsule.anchorHour)
                    put("scanIntervalMinutes", capsule.scanIntervalMinutes)
                },
            )
        }
        return root.toString(2)
    }

    /** 解析并校验备份 JSON，返回预览对象；格式不合法时抛出 [IllegalArgumentException]。 */
    fun parseBackupJson(rawJson: String): ParsedConfigBackup {
        val root = try {
            JSONObject(rawJson)
        } catch (e: Exception) {
            throw IllegalArgumentException("文件内容不是有效的 JSON 配置格式")
        }

        val appName = root.optString("app", "")
        val hasKnownSection = root.has("ima") ||
            root.has("segment") ||
            root.has("geoTrigger") ||
            root.has("calendarCapsule")
        if ((appName.isNotBlank() && appName != "imaRec") || !hasKnownSection) {
            throw IllegalArgumentException("未识别为 imaRec 配置文件，请检查是否选错文件")
        }

        val schemaVersion = root.optInt("schemaVersion", 1)
        val exportedAt = root.optString("exportedAt", "")
        val includeSecrets = root.optBoolean("includeSecrets", false)

        val imaObj = root.optJSONObject("ima")
        val ima = imaObj?.let { obj ->
            ImaConfig(
                enabled = obj.optBoolean("enabled", false),
                clientId = obj.optString("clientId", ""),
                apiKey = obj.optString("apiKey", ""),
                knowledgeBaseId = obj.optString("knowledgeBaseId", ""),
                knowledgeBaseName = obj.optString("knowledgeBaseName", ""),
                allFolders = decodeFolders(obj.optJSONArray("allFolders")),
                activeFolders = decodeFolders(obj.optJSONArray("activeFolders")),
                currentFolderId = obj.optString("currentFolderId", ""),
                inspirationFolderId = obj.optString("inspirationFolderId", ""),
                inspirationFolderName = obj.optString("inspirationFolderName", ""),
                uploadMode = ImaUploadMode.fromKey(obj.optString("uploadMode", null)),
                asrEngine = AsrEngine.fromKey(obj.optString("asrEngine", null)),
                asrEndpoint = obj.optString("asrEndpoint", "")
                    .ifBlank { ImaConfig.DEFAULT_ASR_ENDPOINT },
                asrApiKey = obj.optString("asrApiKey", ""),
                asrModel = obj.optString("asrModel", "")
                    .ifBlank { ImaConfig.DEFAULT_ASR_MODEL },
                doubaoWsUrl = obj.optString("doubaoWsUrl", "")
                    .ifBlank { ImaConfig.DEFAULT_DOUBAO_WS_URL },
                doubaoResourceId = obj.optString("doubaoResourceId", "")
                    .ifBlank { ImaConfig.DEFAULT_DOUBAO_RESOURCE_ID },
                doubaoAppId = obj.optString("doubaoAppId", ""),
                doubaoAccessToken = obj.optString("doubaoAccessToken", ""),
                saveToPublicMusic = obj.optBoolean("saveToPublicMusic", true),
                privacyMode = obj.optBoolean("privacyMode", false),
                uploadDelaySeconds = obj.optInt(
                    "uploadDelaySeconds",
                    ImaConfig.DEFAULT_UPLOAD_DELAY_SECONDS,
                ).coerceIn(0, 600),
            )
        }

        val segObj = root.optJSONObject("segment")
        val segment = segObj?.let { obj ->
            SegmentConfig(
                silencePauseEnabled = obj.optBoolean("silencePauseEnabled", false),
                silenceThresholdDb = obj.optInt("silenceThresholdDb", 50).coerceIn(0, 120),
                silenceSustainMinutes = obj.optInt("silenceSustainMinutes", 5).coerceIn(1, 240),
                stepStartEnabled = obj.optBoolean("stepStartEnabled", true),
                stepStartThreshold = obj.optInt("stepStartThreshold", 20).coerceIn(1, 10000),
                dbCalibrationOffset = obj.optInt("dbCalibrationOffset", 90).coerceIn(0, 200),
                stopAtEnabled = obj.optBoolean("stopAtEnabled", false),
                stopAtHour = obj.optInt("stopAtHour", 22).coerceIn(0, 23),
                stopAtMinute = obj.optInt("stopAtMinute", 0).coerceIn(0, 59),
                quietEndHour = obj.optInt("quietEndHour", 7).coerceIn(0, 23),
                quietEndMinute = obj.optInt("quietEndMinute", 0).coerceIn(0, 59),
                pauseMinutesX = obj.optInt("pauseMinutesX", 5).coerceIn(1, 600),
                pauseMinutesY = obj.optInt("pauseMinutesY", 15).coerceIn(1, 600),
                pauseMinutesZ = obj.optInt("pauseMinutesZ", 30).coerceIn(1, 600),
            )
        }

        val geoObj = root.optJSONObject("geoTrigger")
        val geoHadEnabled = geoObj?.optBoolean("enabled", false) == true
        val geo = geoObj?.let { obj ->
            val locArr = obj.optJSONArray("locations")
            val locations = mutableListOf<GeoLocation>()
            if (locArr != null) {
                for (i in 0 until locArr.length()) {
                    val item = locArr.optJSONObject(i) ?: continue
                    val label = item.optString("label", "")
                    val lat = item.optDouble("latitude", Double.NaN)
                    val lng = item.optDouble("longitude", Double.NaN)
                    if (label.isNotBlank() && !lat.isNaN() && !lng.isNaN()) {
                        locations.add(
                            GeoLocation(
                                id = item.optString("id", "").ifBlank { UUID.randomUUID().toString() },
                                label = label,
                                latitude = lat,
                                longitude = lng,
                                source = item.optString("source", "backup"),
                            ),
                        )
                    }
                }
            }
            GeoTriggerConfig(
                // 导入后默认不自动拉起后台定位服务，由用户在授权定位权限后自行开启
                enabled = false,
                scanIntervalMinutes = obj.optInt("scanIntervalMinutes", 5).coerceIn(1, 60),
                radiusMeters = obj.optInt("radiusMeters", 200).coerceIn(50, 5000),
                leaveToStop = obj.optBoolean("leaveToStop", true),
                locations = locations,
            )
        }

        val capObj = root.optJSONObject("calendarCapsule")
        val capHadEnabled = capObj?.optBoolean("enabled", false) == true
        val capsule = capObj?.let { obj ->
            CalendarCapsuleConfig(
                // 导入后默认不自动拉起日历扫描服务，由用户在授权日历权限后自行开启
                enabled = false,
                targetFolderId = obj.optString("targetFolderId", ""),
                targetFolderName = obj.optString("targetFolderName", ""),
                anchorHour = obj.optInt("anchorHour", 3).coerceIn(0, 23),
                scanIntervalMinutes = obj.optInt("scanIntervalMinutes", 3).coerceIn(1, 5),
            )
        }

        val hasAnySecret = ima != null && (
            ima.apiKey.isNotBlank() ||
                ima.asrApiKey.isNotBlank() ||
                ima.doubaoAccessToken.isNotBlank()
            )

        val summary = buildList {
            if (exportedAt.isNotBlank()) add("备份时间：$exportedAt")
            add(
                if (hasAnySecret) {
                    "密钥状态：包含完整密钥（将覆盖导入）"
                } else {
                    "密钥状态：脱敏配置（将自动保留本机已填密钥）"
                },
            )
            if (ima != null) {
                val kbText = ima.knowledgeBaseName.ifBlank { ima.knowledgeBaseId.ifBlank { "未配置" } }
                add("IMA 知识库：$kbText（主页标签 ${ima.activeFolders.size} 个）")
                add("上传模式：${ima.uploadMode.label} / ${ima.asrEngine.label}")
                add("上传前等待备注：${if (ima.uploadDelaySeconds > 0) "${ima.uploadDelaySeconds} 秒" else "关闭"}")
            }
            if (segment != null) {
                val quietText = if (segment.stopAtEnabled) segment.quietPeriodLabel() else "未开启"
                add("时间段禁用录音：$quietText")
            }
            if (geo != null) {
                add("地理围栏：${geo.locations.size} 个预设地点")
            }
            if (capsule != null && capsule.targetFolderName.isNotBlank()) {
                add("闪念胶囊目标：${capsule.targetFolderName}")
            }
        }

        return ParsedConfigBackup(
            schemaVersion = schemaVersion,
            exportedAt = exportedAt,
            includeSecrets = includeSecrets,
            ima = ima,
            segment = segment,
            geoTrigger = geo,
            calendarCapsule = capsule,
            summaryLines = summary,
            hasAnySecretValue = hasAnySecret,
            hadBackgroundServicesEnabled = geoHadEnabled || capHadEnabled,
        )
    }

    /** 将已校验的配置写入本机 4 套设置中。 */
    fun applyBackup(context: Context, parsed: ParsedConfigBackup) {
        parsed.ima?.let { imported ->
            ImaSettings.get(context).update { current ->
                imported.copy(
                    apiKey = imported.apiKey.ifBlank { current.apiKey },
                    asrApiKey = imported.asrApiKey.ifBlank { current.asrApiKey },
                    doubaoAccessToken = imported.doubaoAccessToken.ifBlank { current.doubaoAccessToken },
                )
            }
        }

        parsed.segment?.let { imported ->
            SegmentSettings.get(context).update { imported }
        }

        parsed.geoTrigger?.let { imported ->
            val geoSettings = GeoTriggerSettings.get(context)
            if (geoSettings.config.value.enabled) {
                LocationTriggerService.stop(context)
            }
            geoSettings.update { imported.copy(enabled = false) }
        }

        parsed.calendarCapsule?.let { imported ->
            val capsuleSettings = CalendarCapsuleSettings.get(context)
            if (capsuleSettings.config.value.enabled) {
                CalendarScanService.stop(context)
            }
            capsuleSettings.update { current ->
                current.copy(
                    enabled = false,
                    targetFolderId = imported.targetFolderId,
                    targetFolderName = imported.targetFolderName,
                    anchorHour = imported.anchorHour,
                    scanIntervalMinutes = imported.scanIntervalMinutes,
                )
            }
        }
    }

    private fun encodeFolders(list: List<FolderOption>): JSONArray =
        JSONArray().apply {
            list.forEach { folder ->
                put(
                    JSONObject().apply {
                        put("id", folder.id)
                        put("name", folder.name)
                    },
                )
            }
        }

    private fun decodeFolders(arr: JSONArray?): List<FolderOption> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val obj = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = obj.optString("id", "")
            if (id.isBlank()) null else FolderOption(id = id, name = obj.optString("name", ""))
        }
    }
}
