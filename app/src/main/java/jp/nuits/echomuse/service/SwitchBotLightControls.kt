package jp.nuits.echomuse.service

import jp.nuits.muse.protocol.CommandFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Base64
import java.util.Locale
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal data class SwitchBotConfig(
    val token: String,
    val secret: String,
    val deviceId: String = "",
)

internal class SwitchBotConfigStore(private val baseDir: File) {
    private val file: File get() = File(baseDir, FILE_NAME)

    fun load(): SwitchBotConfig? {
        val target = file
        if (!target.isFile) return null
        return try {
            val obj = JSONObject(target.readText(Charsets.UTF_8))
            val token = obj.optString("token", "").trim()
            val secret = obj.optString("secret", "").trim()
            val deviceId = obj.optString("deviceId", "").trim()
            if (token.isEmpty() || secret.isEmpty()) null
            else SwitchBotConfig(token = token, secret = secret, deviceId = deviceId)
        } catch (_: Exception) {
            null
        }
    }

    fun save(config: SwitchBotConfig) {
        val token = config.token.trim()
        val secret = config.secret.trim()
        require(token.isNotEmpty() && secret.isNotEmpty()) { "token and secret must not be blank" }
        if (!baseDir.exists() && !baseDir.mkdirs()) {
            throw IOException("Failed to create directory: ${baseDir.absolutePath}")
        }
        val payload = JSONObject()
            .put("token", token)
            .put("secret", secret)
            .put("deviceId", config.deviceId.trim())
            .toString()
        val tmp = File(baseDir, "$FILE_NAME.tmp")
        tmp.writeText(payload, Charsets.UTF_8)
        if (file.exists() && !file.delete()) {
            tmp.delete()
            throw IOException("Failed to replace existing switchbot config")
        }
        if (!tmp.renameTo(file)) {
            tmp.delete()
            throw IOException("Failed to commit switchbot config")
        }
    }

    companion object {
        const val FILE_NAME = "switchbot-config.json"
    }
}

internal object SwitchBotApiClient {
    private const val BASE_URL = "https://api.switch-bot.com/v1.1"
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 8_000
    private val CEILING_LIGHT_TYPES = setOf("Ceiling Light", "Ceiling Light Pro")

    internal fun computeSign(token: String, secret: String, timestampMs: String, nonce: String): String {
        val data = token + timestampMs + nonce
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val raw = mac.doFinal(data.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(raw).uppercase(Locale.ROOT)
    }

    internal fun findCeilingLightId(devicesJson: JSONObject): String? {
        val body = devicesJson.optJSONObject("body") ?: return null
        val list = body.optJSONArray("deviceList") ?: return null
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val type = item.optString("deviceType", "")
            val id = item.optString("deviceId", "").trim()
            if (type in CEILING_LIGHT_TYPES && id.isNotEmpty()) {
                return id
            }
        }
        return null
    }

    fun fetchCeilingLightId(config: SwitchBotConfig): String {
        val resp = request(config, "GET", "/devices", null)
        return findCeilingLightId(resp)
            ?: throw CommandFailure("not_configured", "No SwitchBot Ceiling Light found in your SwitchBot account")
    }

    fun getStatus(config: SwitchBotConfig, deviceId: String): JSONObject {
        val resp = request(config, "GET", "/devices/$deviceId/status", null)
        val body = resp.optJSONObject("body")
            ?: throw CommandFailure("failed", "SwitchBot status response missing body")
        val power = body.optString("power", "").lowercase(Locale.ROOT)
        val result = JSONObject().put("on", power == "on")
        if (body.has("brightness") && !body.isNull("brightness")) {
            result.put("brightness_percent", body.optInt("brightness"))
        }
        if (body.has("colorTemperature") && !body.isNull("colorTemperature")) {
            result.put("color_temperature", body.optInt("colorTemperature"))
        }
        return result
    }

    fun sendCommand(config: SwitchBotConfig, deviceId: String, command: String, parameter: Any) {
        val payload = JSONObject()
            .put("commandType", "command")
            .put("command", command)
            .put("parameter", parameter)
            .toString()
        request(config, "POST", "/devices/$deviceId/commands", payload)
    }

    private fun request(config: SwitchBotConfig, method: String, path: String, jsonBody: String?): JSONObject {
        val t = System.currentTimeMillis().toString()
        val nonce = UUID.randomUUID().toString()
        val sign = computeSign(config.token, config.secret, t, nonce)
        val conn = (URL("$BASE_URL$path").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Authorization", config.token)
            setRequestProperty("t", t)
            setRequestProperty("sign", sign)
            setRequestProperty("nonce", nonce)
            setRequestProperty("Content-Type", "application/json; charset=utf8")
            if (jsonBody != null) {
                doOutput = true
            }
        }
        return try {
            if (jsonBody != null) {
                conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code == 401 || code == 403) {
                throw CommandFailure("auth_failed", "SwitchBot API authentication failed (HTTP $code)")
            }
            if (code !in 200..299) {
                throw CommandFailure("failed", "SwitchBot API request failed (HTTP $code)")
            }
            val json = try {
                JSONObject(text)
            } catch (_: Exception) {
                throw CommandFailure("failed", "Invalid JSON response from SwitchBot API")
            }
            val statusCode = json.optInt("statusCode", -1)
            if (statusCode != 100) {
                val msg = json.optString("message", "statusCode=$statusCode")
                val errCode = if (statusCode == 161 || statusCode == 171) "unreachable" else "failed"
                throw CommandFailure(errCode, "SwitchBot error ($statusCode): $msg")
            }
            json
        } catch (e: CommandFailure) {
            throw e
        } catch (_: SocketTimeoutException) {
            throw CommandFailure("timeout", "SwitchBot API request timed out")
        } catch (e: IOException) {
            throw CommandFailure("unreachable", "Could not reach SwitchBot API: ${e.message ?: "network error"}")
        } finally {
            conn.disconnect()
        }
    }
}

internal object SwitchBotLightControls {
    const val GET_STATUS = "light.get_status"
    const val SET_POWER = "light.set_power"
    const val SET_BRIGHTNESS = "light.set_brightness"
    const val SET_COLOR_TEMP = "light.set_color_temperature"

    const val MIN_BRIGHTNESS = 1
    const val MAX_BRIGHTNESS = 100
    const val MIN_KELVIN = 2700
    const val MAX_KELVIN = 6500

    private val mutex = Mutex()

    internal fun parsePower(params: JSONObject): Boolean {
        val value = params.opt("on")
        if (value !is Boolean) {
            throw CommandFailure("invalid_params", "on must be a boolean")
        }
        return value
    }

    internal fun parseBrightness(params: JSONObject): Int {
        val value = (params.opt("percent") as? Number)?.toDouble()
        if (value == null || value !in MIN_BRIGHTNESS.toDouble()..MAX_BRIGHTNESS.toDouble() || value % 1.0 != 0.0) {
            throw CommandFailure("invalid_params", "percent must be an integer from 1 to 100")
        }
        return value.toInt()
    }

    internal fun parseColorTemperature(params: JSONObject): Int {
        val value = (params.opt("kelvin") as? Number)?.toDouble()
        if (value == null || value !in MIN_KELVIN.toDouble()..MAX_KELVIN.toDouble() || value % 1.0 != 0.0) {
            throw CommandFailure("invalid_params", "kelvin must be an integer from 2700 to 6500")
        }
        return value.toInt()
    }

    suspend fun execute(
        storeDir: File?,
        name: String,
        params: JSONObject,
    ): JSONObject = mutex.withLock {
        val configStore = storeDir?.let { SwitchBotConfigStore(it) }
            ?: throw CommandFailure("not_configured", "SwitchBot is not configured on this device")
        var config = configStore.load()
            ?: throw CommandFailure("not_configured", "SwitchBot token and secret are not configured on this device")

        withContext(Dispatchers.IO) {
            val deviceId = config.deviceId.ifEmpty {
                val resolved = SwitchBotApiClient.fetchCeilingLightId(config)
                config = config.copy(deviceId = resolved)
                runCatching { configStore.save(config) }
                resolved
            }

            when (name) {
                GET_STATUS -> SwitchBotApiClient.getStatus(config, deviceId)
                SET_POWER -> {
                    val on = parsePower(params)
                    SwitchBotApiClient.sendCommand(config, deviceId, if (on) "turnOn" else "turnOff", "default")
                    runCatching { SwitchBotApiClient.getStatus(config, deviceId) }
                        .getOrElse { JSONObject().put("on", on) }
                }
                SET_BRIGHTNESS -> {
                    val percent = parseBrightness(params)
                    SwitchBotApiClient.sendCommand(config, deviceId, "setBrightness", percent)
                    runCatching { SwitchBotApiClient.getStatus(config, deviceId) }
                        .getOrElse { JSONObject().put("on", true).put("brightness_percent", percent) }
                }
                SET_COLOR_TEMP -> {
                    val kelvin = parseColorTemperature(params)
                    SwitchBotApiClient.sendCommand(config, deviceId, "setColorTemperature", kelvin)
                    runCatching { SwitchBotApiClient.getStatus(config, deviceId) }
                        .getOrElse { JSONObject().put("on", true).put("color_temperature", kelvin) }
                }
                else -> throw CommandFailure("unsupported", "unknown light command: $name")
            }
        }
    }
}
