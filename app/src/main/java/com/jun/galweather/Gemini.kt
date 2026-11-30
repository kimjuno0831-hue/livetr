package com.jun.galweather

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class GeminiBlockedException(msg: String) : IOException(msg)
class GeminiRateLimitException(msg: String) : IOException(msg)
/** API 키 문제: 다른 모델로 바꿔도 소용없음 */
class GeminiAuthException(msg: String) : IOException(msg)

/** Gemini API (generateContent) 최소 클라이언트. JSON 응답만 받는다. */
class Gemini(private val apiKey: String, private val model: String) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(100, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .build()

    fun generateJson(system: String, user: String): JSONObject {
        val safety = JSONArray()
        for (cat in listOf(
            "HARM_CATEGORY_HARASSMENT", "HARM_CATEGORY_HATE_SPEECH",
            "HARM_CATEGORY_SEXUALLY_EXPLICIT", "HARM_CATEGORY_DANGEROUS_CONTENT"
        )) safety.put(JSONObject().put("category", cat).put("threshold", "BLOCK_NONE"))

        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", JSONArray().put(
                JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", user)))
            ))
            .put("generationConfig", JSONObject().put("responseMimeType", "application/json"))
            .put("safetySettings", safety)

        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .header("x-goog-api-key", apiKey)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

        val text = executeWithDnsRetry(req).use { res ->
            val s = res.body?.string().orEmpty()
            when {
                res.code == 429 -> throw GeminiRateLimitException("'$model' 사용 한도 초과")
                res.code == 404 -> throw IOException("모델 '$model'을 찾을 수 없음. 설정에서 모델 이름을 확인해줘")
                res.code == 401 || res.code == 403 ||
                    (res.code == 400 && s.contains("API_KEY")) ->
                    throw GeminiAuthException("제미나이 요청 거부 (${res.code}): API 키를 확인해줘. ${errorMessage(s)}")
                res.code == 400 -> throw IOException("'$model' 요청 오류 (400): ${errorMessage(s)}")
                !res.isSuccessful -> throw IOException("제미나이 오류 ${res.code}: ${errorMessage(s)}")
            }
            s
        }

        val root = JSONObject(text)
        root.optJSONObject("promptFeedback")?.optString("blockReason")?.takeIf { it.isNotEmpty() }?.let {
            throw GeminiBlockedException("입력이 차단됨: $it")
        }
        val cand = root.optJSONArray("candidates")?.optJSONObject(0)
            ?: throw GeminiBlockedException("응답 없음")
        val finish = cand.optString("finishReason")
        val parts = cand.optJSONObject("content")?.optJSONArray("parts")
        val sb = StringBuilder()
        if (parts != null) for (i in 0 until parts.length()) {
            val p = parts.optJSONObject(i) ?: continue
            if (p.optBoolean("thought", false)) continue
            sb.append(p.optString("text"))
        }
        if (sb.isBlank()) throw GeminiBlockedException("빈 응답 (finishReason=$finish)")
        return parseLooseJson(sb.toString())
    }

    /** 일시적인 DNS 실패는 잠깐 기다렸다 두 번까지 다시 시도 */
    private fun executeWithDnsRetry(req: Request): okhttp3.Response {
        var last: java.net.UnknownHostException? = null
        repeat(3) { attempt ->
            try {
                return http.newCall(req).execute()
            } catch (e: java.net.UnknownHostException) {
                last = e
                if (attempt < 2) Thread.sleep(5_000)
            }
        }
        throw IOException(
            "제미나이 서버 주소를 찾지 못했어 (generativelanguage.googleapis.com). " +
                "개인 DNS·광고 차단 앱이 이 주소를 막고 있는지 확인해줘", last
        )
    }

    private fun errorMessage(s: String): String =
        try { JSONObject(s).optJSONObject("error")?.optString("message").orEmpty().take(200) } catch (e: Exception) { "" }

    companion object {
        /** 코드블록(```json)으로 감싸 오는 경우까지 처리 */
        fun parseLooseJson(raw: String): JSONObject {
            var t = raw.trim()
            if (t.startsWith("```")) t = t.substringAfter('\n').substringBeforeLast("```")
            val start = t.indexOf('{')
            val end = t.lastIndexOf('}')
            if (start < 0 || end <= start) throw IOException("JSON 형식이 아닌 응답")
            return JSONObject(t.substring(start, end + 1))
        }
    }
}
