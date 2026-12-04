// Bonsai2 (OpenAI-compatible, on worker3) intent parser. The LLM only turns free speech into a
// TvIntent JSON; all navigation stays deterministic in CinemaDriver. Thinking is disabled the same
// way Voicebox does it (chat_template_kwargs.enable_thinking=false).

package dev.shirazi.heytv.command

import dev.shirazi.heytv.util.HeyLog
import dev.shirazi.heytv.util.Prefs
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class LlmParser(private val prefs: Prefs) {

    /** [household] = Memory.promptBlock(), appended to the instructions. */
    fun parse(text: String, household: String = ""): TvIntent? {
        if (prefs.llmApiKey.isBlank()) {
            HeyLog.i("LLM skipped: no API key configured")
            return null
        }
        val body = JSONObject().apply {
            put("model", prefs.llmModel)
            put("temperature", 0)
            put("max_tokens", 160)
            put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
            put("response_format", JSONObject().put("type", "json_object"))
            put("messages", JSONArray()
                // One system message (Bonsai2's template rejects a second): fixed instructions first so
                // the prefix stays cached, the household block appended after them.
                .put(JSONObject().put("role", "system").put("content", if (household.isBlank()) SYSTEM else SYSTEM + "\n\n" + household))
                .put(JSONObject().put("role", "user").put("content", text)))
        }
        val t0 = System.currentTimeMillis()
        return runCatching {
            val conn = (URL("${prefs.llmBaseUrl}/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4000
                readTimeout = 20000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer ${prefs.llmApiKey}")
            }
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            val resp = (if (code in 200..299) conn.inputStream else conn.errorStream).bufferedReader().readText()
            if (code !in 200..299) error("HTTP $code: ${resp.take(200)}")
            val content = JSONObject(resp).getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content")
            val json = content.substring(content.indexOf('{'), content.lastIndexOf('}') + 1)
            TvIntent.fromJson(JSONObject(json), "llm").also {
                HeyLog.i("LLM ${System.currentTimeMillis() - t0} ms: ${it.toJson()}")
            }
        }.onFailure { HeyLog.w("LLM parse failed", it) }.getOrNull()
    }

    companion object {
        private val SYSTEM = """
You turn spoken TV-remote requests into JSON for a movie/TV streaming app. Reply with ONE JSON object only:
{"action": "play|pause|resume|next_source|next_episode|channel|game|schedule|youtube|music|remember|forget|stop|cancel|back|unknown", "title": string|null, "year": int|null,
 "kind": "movie|tv"|null, "season": int|null, "episode": int|null, "reason": string|null}
Rules:
- "next_source" = the stream is bad: buffering, freezing, stuttering, won't load, wrong language, bad quality, "try another link".
- A title said on its own, with no verb ("grumpy old men"), means play it.
- For play: title = the official title, spelled correctly. The speaker may have an accent and speech-to-text makes mistakes: fix them ("iron men" -> "Iron Man", "the cousin vinny" -> "My Cousin Vinny"). But if what was heard is (nearly) a real title itself, keep that one; don't swap it for a more famous film ("grumpier old men" is the 1995 sequel, not "Grumpy Old Men").
- Words like "the original", "the first one", "the old one", "the new one", "the remake" pick a version: drop them from the title and give that version's year ("Superman, the original" -> "Superman", 1978).
- For play, always set kind ("movie" or "tv") when you know it.
- year: the year the user said; if they didn't say one, the release year of the version they most likely mean.
- kind: "tv" if they mention a season/episode or it is a series; "movie" if it is a film; else null.
- "next_episode" = go on to the following episode of the show being watched.
- A season/episode with no show name ("season two episode three") = play with title null and kind "tv".
- "channel" = a live TV channel app; title = the channel ("Al Jazeera"). Saying just the channel name means put it on.
- "game" = put a sports team's game on; title = the team as said ("ducks", "blazers", "oregon"). "schedule" = only asking when a team plays.
- "music" = songs, artists, bands, genres, playlists; title = what to search ("fleetwood mac", "90s country"); reason "song" when it's one specific song.
- "youtube" = YouTube videos (or anything that isn't a movie/show/music, like "how to fix a sink"); title = search words; reason "play" to play the top video, "search" to just show results.
- "play" is only for movies and TV shows.
- "remember" = the person tells you something to keep (reason = the fact, e.g. "the ducks means Oregon"); "forget" = drop something (reason = what).
- Use what you're told about the household: "the show we were watching" is the most recent show; favourites and nicknames apply.
- "stop" = close what's playing ("close this", "turn it off"). If they also name something to put on next ("close this and go to Al Jazeera"), give that action instead: switching closes the old app anyway.
- "cancel" = never mind / no thanks / stray sounds ("oh", "okay"): do nothing.
- "pause"/"hold on" = pause; "resume"/"keep going"/"play" with no title = resume.
Examples:
"play iron man" -> {"action":"play","title":"Iron Man","year":2008,"kind":"movie","season":null,"episode":null,"reason":null}
"superman the original" -> {"action":"play","title":"Superman","year":1978,"kind":"movie","season":null,"episode":null,"reason":null}
"grumpier old man" -> {"action":"play","title":"Grumpier Old Men","year":1995,"kind":"movie","season":null,"episode":null,"reason":null}
"grumpy old men" -> {"action":"play","title":"Grumpy Old Men","year":1993,"kind":"movie","season":null,"episode":null,"reason":null}
"put on severance season two episode three" -> {"action":"play","title":"Severance","year":2022,"kind":"tv","season":2,"episode":3,"reason":null}
"put the ducks game on" -> {"action":"game","title":"ducks","year":null,"kind":null,"season":null,"episode":null,"reason":null}
"when do the blazers play next" -> {"action":"schedule","title":"blazers","year":null,"kind":null,"season":null,"episode":null,"reason":null}
"play some fleetwood mac" -> {"action":"music","title":"fleetwood mac","year":null,"kind":null,"season":null,"episode":null,"reason":null}
"ugh it keeps freezing" -> {"action":"next_source","title":null,"year":null,"kind":null,"season":null,"episode":null,"reason":"keeps freezing"}
""".trim()
    }
}
