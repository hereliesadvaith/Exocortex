package exocortex.app

import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Exocortex on this phone: PostgREST behind nginx, in Termux, at 127.0.0.1. Every app has
 * its own schema (watch, todos, ...); call(schema, fn, args) is POST /api/rpc/<fn> with
 * that schema's profile, as the web pages' exo.rpc does.
 */
object Api {
    const val BASE = "http://127.0.0.1"

    /** Calls <schema>.<fn>(args) and returns its JSON (JSONObject, JSONArray, a value, or null). Blocking. */
    fun call(schema: String, fn: String, args: JSONObject = JSONObject(), timeoutMs: Int = 20_000): Any? {
        val c = URL("$BASE/api/rpc/$fn").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 5_000
            c.readTimeout = timeoutMs
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("Content-Profile", schema)
            c.setRequestProperty("Accept-Profile", schema)
            c.outputStream.use { it.write(args.toString().toByteArray()) }
            val code = c.responseCode
            val body = (if (code < 300) c.inputStream else c.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            if (code >= 300) {
                val msg = runCatching { JSONObject(body).optString("message") }.getOrNull()?.takeIf { it.isNotBlank() }
                throw IOException(msg ?: "Exocortex answered $code")
            }
            return if (body.isBlank()) null else JSONTokener(body).nextValue().takeUnless { it == JSONObject.NULL }
        } catch (e: java.net.ConnectException) {
            throw IOException("Exocortex isn't running on this phone (nothing on $BASE)")
        } finally {
            c.disconnect()
        }
    }

    fun obj(schema: String, fn: String, args: JSONObject = JSONObject()) = call(schema, fn, args) as? JSONObject
        ?: throw IOException("$schema.$fn returned nothing")
}
