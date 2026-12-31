package jp.nuits.echomuse.wake

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

data class CustomWakeProfile(
    val version: Int = CURRENT_VERSION,
    val enabled: Boolean = true,
    val threshold: Float,
    val calibratedThreshold: Float,
    val templates: List<List<FloatArray>>,
) {
    val isRegistered: Boolean get() = templates.isNotEmpty()

    companion object {
        const val CURRENT_VERSION = 1
    }
}

/**
 * Persists only numeric MFCC feature templates and threshold metadata as JSON.
 * Raw audio (PCM/WAV) is never written to storage.
 */
class CustomWakeStore(private val baseDir: File) {

    private val profileFile: File get() = File(baseDir, FILE_NAME)

    fun load(): CustomWakeProfile? {
        val file = profileFile
        if (!file.isFile) return null
        return try {
            fromJson(file.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    fun save(profile: CustomWakeProfile) {
        if (!baseDir.exists() && !baseDir.mkdirs()) {
            throw IOException("Failed to create directory: ${baseDir.absolutePath}")
        }
        val json = toJson(profile)
        val tmp = File(baseDir, "$FILE_NAME.tmp")
        tmp.writeText(json, Charsets.UTF_8)
        if (profileFile.exists() && !profileFile.delete()) {
            tmp.delete()
            throw IOException("Failed to replace existing custom wake profile")
        }
        if (!tmp.renameTo(profileFile)) {
            tmp.delete()
            throw IOException("Failed to commit custom wake profile")
        }
    }

    fun delete(): Boolean {
        val tmp = File(baseDir, "$FILE_NAME.tmp")
        if (tmp.exists()) tmp.delete()
        return !profileFile.exists() || profileFile.delete()
    }

    companion object {
        const val FILE_NAME = "custom_wake_profile.json"

        fun toJson(profile: CustomWakeProfile): String {
            val root = JSONObject()
            root.put("version", profile.version)
            root.put("enabled", profile.enabled)
            root.put("threshold", profile.threshold.toDouble())
            root.put("calibratedThreshold", profile.calibratedThreshold.toDouble())

            val templatesArr = JSONArray()
            for (template in profile.templates) {
                val framesArr = JSONArray()
                for (frame in template) {
                    val vecArr = JSONArray()
                    for (v in frame) {
                        vecArr.put(if (v.isFinite()) v.toDouble() else 0.0)
                    }
                    framesArr.put(vecArr)
                }
                templatesArr.put(framesArr)
            }
            root.put("templates", templatesArr)
            return root.toString()
        }

        fun fromJson(raw: String): CustomWakeProfile? {
            if (raw.isBlank()) return null
            val root = JSONObject(raw)
            val version = root.optInt("version", -1)
            if (version != CustomWakeProfile.CURRENT_VERSION) return null

            val enabled = root.optBoolean("enabled", true)
            val threshold = root.optDouble("threshold", Double.NaN).toFloat()
            val calibratedThreshold = root.optDouble("calibratedThreshold", threshold.toDouble()).toFloat()
            if (!threshold.isFinite() || !calibratedThreshold.isFinite()) return null

            val templatesArr = root.optJSONArray("templates") ?: return null
            val templates = mutableListOf<List<FloatArray>>()
            for (t in 0 until templatesArr.length()) {
                val framesArr = templatesArr.optJSONArray(t) ?: return null
                val frames = mutableListOf<FloatArray>()
                for (f in 0 until framesArr.length()) {
                    val vecArr = framesArr.optJSONArray(f) ?: return null
                    val vec = FloatArray(vecArr.length()) { d ->
                        val v = vecArr.optDouble(d, 0.0).toFloat()
                        if (v.isFinite()) v else 0f
                    }
                    if (vec.isEmpty()) return null
                    frames.add(vec)
                }
                if (frames.isEmpty()) return null
                templates.add(frames)
            }
            if (templates.isEmpty()) return null

            return CustomWakeProfile(
                version = version,
                enabled = enabled,
                threshold = threshold.coerceIn(DtwMatcher.MIN_THRESHOLD, DtwMatcher.MAX_THRESHOLD),
                calibratedThreshold = calibratedThreshold.coerceIn(DtwMatcher.MIN_THRESHOLD, DtwMatcher.MAX_THRESHOLD),
                templates = templates,
            )
        }
    }
}
