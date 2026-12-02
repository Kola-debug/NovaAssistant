package com.nova.assistant

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Calendar
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.random.Random

/** What Nova says back, plus an optional action (Intent) to run after speaking. */
data class AssistantReply(
    val speech: String,
    val action: Intent? = null,
    val fallback: Intent? = null,
    val expectReply: Boolean = false
)

/**
 * The "brain" of the assistant: turns a sentence into a reply/action.
 * Each skill returns null if it doesn't handle the sentence, so the next skill gets a chance.
 */
class CommandProcessor(private val ctx: Context, private val store: Store) {

    private var pendingSearch: String? = null
    private var pendingTimer = false
    private var pendingAlarm = false
    private var pendingWeather = false
    private var torchOn = false

    private val audio by lazy { ctx.getSystemService(AudioManager::class.java) }

    suspend fun handle(input: String): AssistantReply {
        val t = normalize(input)
        if (t.isEmpty()) return AssistantReply("Sorry, I didn't catch that.")

        // ----- Follow-up answers to a question Nova asked -----
        val searchQ = pendingSearch
        if (searchQ != null) {
            pendingSearch = null
            if (isYes(t)) return webSearch(searchQ)
            if (isNo(t)) return AssistantReply("Okay, no problem.")
        }
        if (pendingTimer) {
            pendingTimer = false
            val s = parseDuration(t)
            if (s > 0) return startTimer(s)
        }
        if (pendingAlarm) {
            pendingAlarm = false
            val c = parseClock(t)
            if (c != null) return setAlarm(c, null)
        }
        if (pendingWeather) {
            pendingWeather = false
            if (!isNo(t)) return weather(t.removePrefix("in ").removePrefix("for ").trim())
        }

        // ----- Skills, in priority order -----
        return stop(t) ?: help(t) ?: smallTalk(t) ?: names(t) ?: timeDate(t)
            ?: alarm(t) ?: timer(t) ?: reminder(t) ?: notes(t) ?: shopping(t)
            ?: names2(t) ?: call(t) ?: sms(t) ?: device(t) ?: media(t)
            ?: weatherCmd(t) ?: navigate(t) ?: play(t) ?: settings(t) ?: openApp(t)
            ?: search(t) ?: math(t) ?: wiki(t)
            ?: fallback(input.trim())
    }

    // =====================================================================
    // Text helpers
    // =====================================================================

    private fun normalize(s: String): String {
        var t = s.lowercase(Locale.ROOT).trim()
            .replace("’", "'")
            .replace("what's", "what is")
            .replace("who's", "who is")
            .replace("where's", "where is")
            .replace(Regex("""^(hey |ok |okay )?${Regex.escape(store.wakeWord.lowercase())}[,.]?\s*"""), "")
            .replace(Regex("""[?!]+$"""), "")
            .replace(Regex("""\.$"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
        t = t.replace(Regex("""^(please|can you|could you|would you|will you|i want you to|i'd like you to)\s+"""), "")
        t = t.replace(Regex("""\s+(please|for me)$"""), "")
        return t.trim()
    }

    private fun isYes(t: String) =
        Regex("""^(yes|yeah|yep|yup|sure|ok|okay|please|do it|go ahead|yes please|of course)$""").matches(t)

    private fun isNo(t: String) =
        Regex("""^(no|nope|nah|no thanks|no thank you|cancel|never mind|nevermind|don't)$""").matches(t)

    private fun cap(s: String) = s.trim().replaceFirstChar { it.titlecase(Locale.getDefault()) }

    private fun youify(s: String) = (" $s ")
        .replace(" my ", " your ").replace(" me ", " you ").replace(" i ", " you ").trim()

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun has(permission: String) =
        ContextCompat.checkSelfPermission(ctx, permission) == PackageManager.PERMISSION_GRANTED

    private fun fmtClock(h: Int, m: Int): String =
        LocalTime.of(h, m).format(DateTimeFormatter.ofPattern("h:mm a", Locale.US))

    private fun humanize(totalSeconds: Int): String {
        val h = totalSeconds / 3600
        val m = (totalSeconds % 3600) / 60
        val s = totalSeconds % 60
        val parts = mutableListOf<String>()
        if (h > 0) parts += "$h hour${if (h == 1) "" else "s"}"
        if (m > 0) parts += "$m minute${if (m == 1) "" else "s"}"
        if (s > 0) parts += "$s second${if (s == 1) "" else "s"}"
        return parts.joinToString(" and ")
    }

    private fun fmtNum(d: Double): String =
        if (d == Math.floor(d) && !d.isInfinite() && kotlin.math.abs(d) < 1e15) d.toLong().toString()
        else String.format(Locale.US, "%.4f", d).trimEnd('0').trimEnd('.')

    private val wordNums = mapOf(
        "a" to 1, "an" to 1, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5,
        "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10, "fifteen" to 15,
        "twenty" to 20, "thirty" to 30, "forty" to 40, "forty five" to 45, "sixty" to 60
    )

    /** "5 minutes", "1 hour and 30 minutes", "half an hour", "ten seconds" -> seconds */
    private fun parseDuration(text: String): Int {
        val t = text.replace("half an hour", "30 minutes").replace("a half hour", "30 minutes")
            .replace("quarter of an hour", "15 minutes").replace("a quarter hour", "15 minutes")
        var total = 0
        Regex("""(\d+|forty five|an?|one|two|three|four|five|six|seven|eight|nine|ten|fifteen|twenty|thirty|forty|sixty)\s*(hours?|hrs?|minutes?|mins?|seconds?|secs?)\b""")
            .findAll(t).forEach { m ->
                val n = m.groupValues[1].toIntOrNull() ?: wordNums[m.groupValues[1]] ?: 0
                val unit = m.groupValues[2]
                total += when {
                    unit.startsWith("h") -> n * 3600
                    unit.startsWith("m") -> n * 60
                    else -> n
                }
            }
        return total
    }

    private data class Clock(val hour: Int, val minute: Int, val explicitAmPm: Boolean)

    /** "7", "7:30", "7 30 pm", "19:00", "6 a.m." -> Clock */
    private fun parseClock(text: String): Clock? {
        if (text.contains("noon")) return Clock(12, 0, true)
        if (text.contains("midnight")) return Clock(0, 0, true)
        val m = Regex("""(\d{1,2})(?:[:.\s](\d{2}))?\s*(a\.?\s?m\.?|p\.?\s?m\.?)?""").find(text) ?: return null
        var h = m.groupValues[1].toInt()
        val min = m.groupValues[2].ifEmpty { "0" }.toInt()
        val ampm = m.groupValues[3].replace(".", "").replace(" ", "")
        if (ampm == "pm" && h < 12) h += 12
        if (ampm == "am" && h == 12) h = 0
        if (h > 23 || min > 59) return null
        return Clock(h, min, ampm.isNotEmpty())
    }

    private fun nextOccurrence(c: Clock): Long {
        val now = System.currentTimeMillis()
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, c.hour)
            set(Calendar.MINUTE, c.minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (!c.explicitAmPm && c.hour in 1..11 && cal.timeInMillis <= now) cal.add(Calendar.HOUR_OF_DAY, 12)
        if (cal.timeInMillis <= now) cal.add(Calendar.DAY_OF_YEAR, 1)
        return cal.timeInMillis
    }

    // =====================================================================
    // Skills
    // =====================================================================

    private fun stop(t: String): AssistantReply? {
        if (!Regex("""^(stop|cancel|never mind|nevermind|quiet|be quiet|shut up|that is all|that's all|nothing|goodbye|bye|see you)$""").matches(t)) return null
        if (t == "stop" && audio.isMusicActive) mediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
        return AssistantReply(if (t.startsWith("bye") || t.startsWith("goodbye") || t.startsWith("see you")) "Goodbye!" else "Okay.")
    }

    private fun help(t: String): AssistantReply? {
        if (!Regex("""^(help|commands|what can you do|what can i say|what are your commands|what do you do)$""").matches(t)) return null
        return AssistantReply(
            "Here are some things you can say: " +
                "What time is it. What's the weather in Manila. Set an alarm for 6:30 AM. " +
                "Set a timer for 10 minutes. Remind me to call mom in 20 minutes. " +
                "Take a note: buy milk. Read my notes. Add eggs to my shopping list. " +
                "Call John. Text Sarah saying I'm on my way. Open WhatsApp. " +
                "Play Coldplay on Spotify. Pause. Next song. Volume up. " +
                "Turn on the flashlight. Battery level. Navigate to the airport. " +
                "Who is Albert Einstein. What is 25 times 4. Tell me a joke. Flip a coin."
        )
    }

    private val jokes = listOf(
        "Why don't scientists trust atoms? Because they make up everything.",
        "I told my phone I needed a break. It gave me a KitKat update.",
        "Why did the scarecrow win an award? He was outstanding in his field.",
        "What do you call a fake noodle? An impasta.",
        "Why did the computer go to the doctor? It caught a virus.",
        "I'm reading a book about anti-gravity. It's impossible to put down.",
        "Why do programmers prefer dark mode? Because light attracts bugs.",
        "What did the ocean say to the beach? Nothing, it just waved."
    )

    private fun smallTalk(t: String): AssistantReply? {
        val name = store.userName?.let { ", $it" } ?: ""
        return when {
            Regex("""^(hi|hello|hey|hiya|yo|good morning|good afternoon|good evening)( there)?$""").matches(t) -> {
                val hour = LocalTime.now().hour
                val part = when (hour) { in 5..11 -> "Good morning"; in 12..17 -> "Good afternoon"; else -> "Good evening" }
                AssistantReply("$part$name! How can I help?")
            }
            t.contains("how are you") -> AssistantReply("I'm doing great, thanks for asking! How can I help you?")
            Regex("""^(thanks|thank you|thank you so much|thanks a lot|cheers)$""").matches(t) -> AssistantReply("You're welcome$name!")
            Regex("""(who are you|what is your name|your name)""").containsMatchIn(t) ->
                AssistantReply("I'm ${cap(store.wakeWord)}, your personal voice assistant.")
            Regex("""who (made|created|built) you""").containsMatchIn(t) -> AssistantReply("I was built as a custom Android app — by you!")
            Regex("""(tell me a joke|say something funny|make me laugh|a joke)""").containsMatchIn(t) -> AssistantReply(jokes.random())
            Regex("""(flip|toss) a coin""").containsMatchIn(t) -> AssistantReply("It's ${if (Random.nextBoolean()) "heads" else "tails"}.")
            Regex("""roll (a |the )?(die|dice)""").containsMatchIn(t) -> AssistantReply("You rolled a ${Random.nextInt(1, 7)}.")
            t == "good night" -> AssistantReply("Good night$name! Sleep well.")
            t == "i love you" -> AssistantReply("That's sweet. I'm always here to help!")
            else -> Regex("""random number (?:between|from) (\d+) (?:and|to) (\d+)""").find(t)?.let {
                val a = it.groupValues[1].toLong(); val b = it.groupValues[2].toLong()
                val lo = minOf(a, b); val hi = maxOf(a, b)
                AssistantReply("Your number is ${Random.nextLong(lo, hi + 1)}.")
            }
        }
    }

    private fun names(t: String): AssistantReply? {
        Regex("""^(?:my name is|call me)\s+([\p{L} '-]+)$""").find(t)?.let {
            val n = cap(it.groupValues[1])
            store.userName = n
            return AssistantReply("Nice to meet you, $n! I'll remember that.")
        }
        if (Regex("""^(what is my name|who am i|do you know my name)$""").matches(t)) {
            return AssistantReply(store.userName?.let { "Your name is $it." }
                ?: "I don't know your name yet. Say, my name is, followed by your name.")
        }
        return null
    }

    private fun names2(t: String): AssistantReply? {
        Regex("""^(?:set my city to|my city is|i live in|set my location to)\s+(.+)$""").find(t)?.let {
            val c = cap(it.groupValues[1])
            store.city = c
            return AssistantReply("Got it. I'll use $c for weather.")
        }
        return null
    }

    private fun timeDate(t: String): AssistantReply? {
        if (Regex("""^(what time is it|what is the time|tell me the time|the time|time|current time|what is the current time)( now| right now)?$""").matches(t)) {
            return AssistantReply("It's ${LocalTime.now().format(DateTimeFormatter.ofPattern("h:mm a", Locale.US))}.")
        }
        if (Regex("""^(what is (the|today's) date|today's date|what day is (it|today)|what is today|the date|date|what date is it)( today)?$""").matches(t)) {
            return AssistantReply("Today is ${LocalDate.now().format(DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy", Locale.US))}.")
        }
        if (Regex("""^what (day|date) is (it )?tomorrow$""").matches(t)) {
            return AssistantReply("Tomorrow is ${LocalDate.now().plusDays(1).format(DateTimeFormatter.ofPattern("EEEE, MMMM d", Locale.US))}.")
        }
        return null
    }

    // ---------------- Alarms, timers, reminders ----------------

    private fun alarm(t: String): AssistantReply? {
        if (!t.contains("alarm") && !t.startsWith("wake me")) return null
        if (Regex("""(show|list|open|see)( me)?( my| the)? alarms?""").containsMatchIn(t)) {
            return AssistantReply("Opening your alarms.", Intent(AlarmClock.ACTION_SHOW_ALARMS))
        }
        val clock = parseClock(t)
        if (clock == null) {
            pendingAlarm = true
            return AssistantReply("What time should I set the alarm for?", expectReply = true)
        }
        val label = Regex("""(?:called|named|labeled|labelled)\s+(.+)$""").find(t)?.groupValues?.get(1)
        return setAlarm(clock, label)
    }

    private fun setAlarm(c: Clock, label: String?): AssistantReply {
        var hour = c.hour
        // "alarm for 7" without AM/PM keeps 7 (morning), which is what most people mean.
        if (hour > 23) hour = 23
        val i = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, c.minute)
            .putExtra(AlarmClock.EXTRA_MESSAGE, label?.let { cap(it) } ?: "Nova alarm")
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        return AssistantReply("Alarm set for ${fmtClock(hour, c.minute)}.", i)
    }

    private fun timer(t: String): AssistantReply? {
        if (!t.contains("timer")) return null
        if (Regex("""(stop|cancel|delete|show|check)( the| my)? timers?""").containsMatchIn(t) || t.contains("how much time")) {
            return AssistantReply("Opening your timers.", Intent(AlarmClock.ACTION_SHOW_TIMERS))
        }
        val s = parseDuration(t)
        if (s <= 0) {
            pendingTimer = true
            return AssistantReply("For how long?", expectReply = true)
        }
        return startTimer(s)
    }

    private fun startTimer(seconds: Int): AssistantReply {
        val i = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_MESSAGE, "Nova timer")
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        return AssistantReply("Timer set for ${humanize(seconds)}.", i)
    }

    private fun reminder(t: String): AssistantReply? {
        if (!t.startsWith("remind me")) return null
        val now = System.currentTimeMillis()
        var task: String? = null
        var at: Long? = null
        var whenText = ""

        val inTo = Regex("""^remind me in (.+?) to (.+)$""").find(t)
        if (inTo != null) {
            val s = parseDuration(inTo.groupValues[1])
            if (s > 0) { task = inTo.groupValues[2]; at = now + s * 1000L; whenText = "in ${humanize(s)}" }
        }
        if (at == null) {
            val toIn = Regex("""^remind me (?:to )?(.+) in (.+)$""").find(t)
            if (toIn != null) {
                val s = parseDuration(toIn.groupValues[2])
                if (s > 0) { task = toIn.groupValues[1]; at = now + s * 1000L; whenText = "in ${humanize(s)}" }
            }
        }
        if (at == null) {
            val atTo = Regex("""^remind me at (.+?) to (.+)$""").find(t)
            val c = atTo?.let { parseClock(it.groupValues[1]) }
            if (atTo != null && c != null) {
                task = atTo.groupValues[2]; at = nextOccurrence(c)
            }
        }
        if (at == null) {
            val toAt = Regex("""^remind me (?:to )?(.+) at (.+)$""").find(t)
            val c = toAt?.let { parseClock(it.groupValues[2]) }
            if (toAt != null && c != null) {
                task = toAt.groupValues[1]; at = nextOccurrence(c)
            }
        }

        val finalTask = task
        val finalAt = at
        if (finalTask.isNullOrBlank() || finalAt == null) {
            return AssistantReply("Try saying: remind me to call mom in 10 minutes, or remind me to pay the bill at 5 PM.")
        }
        if (whenText.isEmpty()) {
            val cal = Calendar.getInstance().apply { timeInMillis = finalAt }
            val sameDay = Calendar.getInstance().get(Calendar.DAY_OF_YEAR) == cal.get(Calendar.DAY_OF_YEAR)
            whenText = "at ${fmtClock(cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))}${if (sameDay) "" else " tomorrow"}"
        }
        scheduleReminder(cap(finalTask), finalAt)
        return AssistantReply("Okay, I'll remind you to ${youify(finalTask)} $whenText.")
    }

    private fun scheduleReminder(task: String, atMillis: Long) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val id = (atMillis % Int.MAX_VALUE).toInt()
        val i = Intent(ctx, ReminderReceiver::class.java)
            .putExtra(ReminderReceiver.EXTRA_TASK, task)
            .putExtra(ReminderReceiver.EXTRA_ID, id)
        val pi = PendingIntent.getBroadcast(ctx, id, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        try {
            if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi)
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi)
            }
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi)
        }
    }

    // ---------------- Notes & shopping list ----------------

    private fun notes(t: String): AssistantReply? {
        Regex("""^(?:take a note|make a note|note down|write down|add a note|save a note|note|remember)(?: that| to)?[:,]?\s+(.+)$""").find(t)?.let {
            val note = cap(it.groupValues[1])
            val list = store.getList("notes"); list.add(note); store.putList("notes", list)
            return AssistantReply("Noted: $note.")
        }
        if (Regex("""(delete|clear|erase|remove) (all )?(of )?my notes""").containsMatchIn(t)) {
            store.putList("notes", emptyList())
            return AssistantReply("All your notes have been deleted.")
        }
        if (Regex("""((read|show|list|tell)( me)?|what are) my notes|what is in my notes|^my notes$""").containsMatchIn(t)) {
            val list = store.getList("notes")
            if (list.isEmpty()) return AssistantReply("You don't have any notes yet.")
            val recent = list.takeLast(10)
            val body = recent.mapIndexed { i, n -> "${i + 1}. $n" }.joinToString(". ")
            return AssistantReply("You have ${list.size} note${if (list.size == 1) "" else "s"}. $body.")
        }
        return null
    }

    private fun shopping(t: String): AssistantReply? {
        if (!Regex("""(shopping|grocery) list""").containsMatchIn(t)) return null
        val key = "shopping"
        Regex("""^(?:add|put)\s+(.+?)\s+(?:to|on)\s+(?:my |the )?(?:shopping|grocery) list$""").find(t)?.let {
            val items = it.groupValues[1].split(Regex(",\\s*|\\s+and\\s+")).map { s -> s.trim() }.filter { s -> s.isNotEmpty() }
            val list = store.getList(key)
            items.forEach { item -> if (list.none { x -> x.equals(item, true) }) list.add(item) }
            store.putList(key, list)
            return AssistantReply("Added ${items.joinToString(" and ")} to your shopping list.")
        }
        Regex("""^(?:remove|delete|take)\s+(.+?)\s+(?:from|off)\s+(?:my |the )?(?:shopping|grocery) list$""").find(t)?.let {
            val item = it.groupValues[1].trim()
            val list = store.getList(key)
            val removed = list.removeAll { x -> x.equals(item, true) }
            store.putList(key, list)
            return AssistantReply(if (removed) "Removed $item from your shopping list." else "$item isn't on your shopping list.")
        }
        if (Regex("""(clear|empty|delete|erase|reset)""").containsMatchIn(t)) {
            store.putList(key, emptyList())
            return AssistantReply("Your shopping list is now empty.")
        }
        val list = store.getList(key)
        return AssistantReply(
            if (list.isEmpty()) "Your shopping list is empty."
            else "You have ${list.size} item${if (list.size == 1) "" else "s"} on your shopping list: ${list.joinToString(", ")}."
        )
    }

    // ---------------- Phone: calls & messages ----------------

    private fun findContact(name: String): Pair<String, String>? {
        if (!has(Manifest.permission.READ_CONTACTS)) return null
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        val selection = "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?"
        ctx.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI, projection, selection, arrayOf("%$name%"),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
        )?.use { c ->
            if (c.moveToFirst()) return c.getString(0) to c.getString(1)
        }
        return null
    }

    private fun resolveNumber(target: String): Pair<String, String>? {
        val digits = target.replace(Regex("""[\s\-().]"""), "")
        if (Regex("""^\+?\d{3,}$""").matches(digits)) return digits to digits
        return findContact(target)
    }

    private fun call(t: String): AssistantReply? {
        val m = Regex("""^(?:call|phone|dial|ring)\s+(.+)$""").find(t) ?: return null
        val target = m.groupValues[1].trim()
        val (label, number) = resolveNumber(target) ?: return AssistantReply(
            if (!has(Manifest.permission.READ_CONTACTS)) "I need permission to read your contacts to find $target."
            else "I couldn't find $target in your contacts."
        )
        val action = if (has(Manifest.permission.CALL_PHONE)) Intent.ACTION_CALL else Intent.ACTION_DIAL
        return AssistantReply("Calling $label.", Intent(action, Uri.parse("tel:" + Uri.encode(number))))
    }

    private fun sms(t: String): AssistantReply? {
        val m = Regex("""^(?:text|message|sms|send (?:a )?(?:text|message|sms) to)\s+(.+?)(?:\s+(?:saying|that says|that|say)\s+(.+))?$""").find(t)
            ?: return null
        val target = m.groupValues[1].trim()
        val body = m.groupValues[2].trim()
        val (label, number) = resolveNumber(target) ?: return AssistantReply("I couldn't find $target in your contacts.")
        val i = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(number)))
        if (body.isNotEmpty()) i.putExtra("sms_body", cap(body))
        return AssistantReply(if (body.isNotEmpty()) "Opening a message to $label. Just tap send." else "Opening a message to $label.", i)
    }

    // ---------------- Device controls ----------------

    private fun device(t: String): AssistantReply? {
        // Flashlight
        if (Regex("""\b(flash ?light|torch|flash)\b""").containsMatchIn(t)) {
            val on = when {
                Regex("""\b(off|disable|stop)\b""").containsMatchIn(t) -> false
                Regex("""\b(on|enable|start)\b""").containsMatchIn(t) -> true
                else -> !torchOn
            }
            return try {
                val cm = ctx.getSystemService(CameraManager::class.java)
                val id = cm.cameraIdList.firstOrNull {
                    cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                } ?: return AssistantReply("This phone doesn't have a flashlight.")
                cm.setTorchMode(id, on)
                torchOn = on
                AssistantReply(if (on) "Flashlight on." else "Flashlight off.")
            } catch (e: Exception) {
                AssistantReply("I couldn't control the flashlight. The camera may be in use.")
            }
        }

        // Battery
        if (t.contains("battery")) {
            val bm = ctx.getSystemService(BatteryManager::class.java)
            val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val charging = bm.isCharging
            return AssistantReply("Your battery is at $level percent${if (charging) " and charging" else ""}.")
        }

        // Volume
        if (Regex("""\b(volume|louder|quieter|softer|mute|unmute)\b""").containsMatchIn(t)) {
            val stream = AudioManager.STREAM_MUSIC
            val max = audio.getStreamMaxVolume(stream)
            Regex("""(?:set |change )?(?:the )?volume to (\d+)""").find(t)?.let {
                val pct = it.groupValues[1].toInt().coerceIn(0, 100)
                audio.setStreamVolume(stream, (max * pct / 100.0).roundToInt(), AudioManager.FLAG_SHOW_UI)
                return AssistantReply("Volume set to $pct percent.")
            }
            return when {
                t.contains("unmute") -> { audio.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI); AssistantReply("Sound is back on.") }
                t.contains("mute") -> { audio.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI); AssistantReply("Muted.") }
                Regex("""(max|maximum|full)""").containsMatchIn(t) -> { audio.setStreamVolume(stream, max, AudioManager.FLAG_SHOW_UI); AssistantReply("Volume at maximum.") }
                Regex("""(up|louder|increase|raise|higher)""").containsMatchIn(t) -> {
                    repeat(2) { audio.adjustStreamVolume(stream, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI) }
                    AssistantReply("Volume up.")
                }
                Regex("""(down|quieter|softer|decrease|lower|reduce)""").containsMatchIn(t) -> {
                    repeat(2) { audio.adjustStreamVolume(stream, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI) }
                    AssistantReply("Volume down.")
                }
                else -> {
                    val pct = (audio.getStreamVolume(stream) * 100.0 / max).roundToInt()
                    AssistantReply("The volume is at $pct percent.")
                }
            }
        }

        // Camera
        if (Regex("""(take a (photo|picture|selfie|pic)|open (the )?camera)""").containsMatchIn(t)) {
            return AssistantReply("Opening the camera.", Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))
        }
        return null
    }

    private fun mediaKey(code: Int) {
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    private fun media(t: String): AssistantReply? {
        return when {
            Regex("""^(pause|stop)( the)?( music| song| playback| audio| video)?$""").matches(t) -> {
                mediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE); AssistantReply("Paused.")
            }
            Regex("""^(resume|continue|unpause)( the)?( music| song| playback)?$""").matches(t) -> {
                mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY); AssistantReply("Resuming.")
            }
            Regex("""^(next|skip)( song| track| this song| this)?$|^skip (this|the) (song|track)$|^play (the )?next song$""").matches(t) -> {
                mediaKey(KeyEvent.KEYCODE_MEDIA_NEXT); AssistantReply("Next track.")
            }
            Regex("""^(previous|last|go back)( song| track)$|^play (the )?previous song$""").matches(t) -> {
                mediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS); AssistantReply("Previous track.")
            }
            else -> null
        }
    }

    // ---------------- Weather (Open-Meteo, free, no API key) ----------------

    private suspend fun weatherCmd(t: String): AssistantReply? {
        if (!Regex("""\b(weather|temperature|forecast|will it rain|is it raining|umbrella|how hot|how cold)\b""").containsMatchIn(t)) return null
        val city = Regex("""\b(?:in|for|at)\s+([\p{L} .'-]+?)(?:\s+(?:today|now|right now|this week))?$""").find(t)?.groupValues?.get(1)?.trim()
            ?: store.city
        if (city.isNullOrBlank()) {
            pendingWeather = true
            return AssistantReply("Which city? Tip: say 'set my city to' and your city, so I always know.", expectReply = true)
        }
        return weather(city)
    }

    private fun weatherDesc(code: Int): String = when (code) {
        0 -> "clear skies"
        1 -> "mostly clear"
        2 -> "partly cloudy"
        3 -> "overcast"
        45, 48 -> "foggy"
        51, 53, 55, 56, 57 -> "drizzling"
        61, 63, 66 -> "raining"
        65, 67 -> "raining heavily"
        71, 73, 75, 77 -> "snowing"
        80, 81 -> "showery"
        82 -> "having violent rain showers"
        85, 86 -> "having snow showers"
        95, 96, 99 -> "stormy with thunder"
        else -> "mixed conditions"
    }

    private suspend fun weather(city: String): AssistantReply = withContext(Dispatchers.IO) {
        try {
            val geo = JSONObject(Http.get("https://geocoding-api.open-meteo.com/v1/search?count=1&language=en&name=" + enc(city)))
            val results = geo.optJSONArray("results")
            if (results == null || results.length() == 0) return@withContext AssistantReply("I couldn't find a place called $city.")
            val place = results.getJSONObject(0)
            val lat = place.getDouble("latitude")
            val lon = place.getDouble("longitude")
            val name = place.optString("name", cap(city))

            val url = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
                "&current=temperature_2m,relative_humidity_2m,weather_code,wind_speed_10m" +
                "&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
                "&timezone=auto&forecast_days=1"
            val w = JSONObject(Http.get(url))
            val cur = w.getJSONObject("current")
            val temp = cur.getDouble("temperature_2m").roundToInt()
            val code = cur.optInt("weather_code", -1)
            val humidity = cur.optInt("relative_humidity_2m", -1)
            val daily = w.getJSONObject("daily")
            val hi = daily.getJSONArray("temperature_2m_max").getDouble(0).roundToInt()
            val lo = daily.getJSONArray("temperature_2m_min").getDouble(0).roundToInt()
            val rain = daily.optJSONArray("precipitation_probability_max")?.optInt(0, 0) ?: 0

            AssistantReply(
                "Right now in $name it's $temp degrees Celsius and ${weatherDesc(code)}. " +
                    "Today's high is $hi and the low is $lo, with a $rain percent chance of rain." +
                    if (humidity >= 0) " Humidity is $humidity percent." else ""
            )
        } catch (e: Exception) {
            AssistantReply("I couldn't get the weather right now. Please check your internet connection.")
        }
    }

    // ---------------- Maps ----------------

    private fun navigate(t: String): AssistantReply? {
        Regex("""^(?:navigate to|directions to|get directions to|take me to|how do i get to|drive to|route to|go to)\s+(.+)$""").find(t)?.let {
            val place = it.groupValues[1]
            return AssistantReply(
                "Getting directions to $place.",
                Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(place))),
                Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(place)))
            )
        }
        Regex("""^(?:find |show me |search for |where is the nearest |where is a )?(.+?) (?:near me|nearby|around here)$""").find(t)?.let {
            val place = it.groupValues[1]
            return AssistantReply("Here are ${place}s near you.", Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(place))))
        }
        Regex("""^(?:show|open|find) (.+) (?:on|in) (?:the )?maps?$""").find(t)?.let {
            val place = it.groupValues[1]
            return AssistantReply("Showing $place on the map.", Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(place))))
        }
        return null
    }

    // ---------------- Music ----------------

    private fun play(t: String): AssistantReply? {
        val m = Regex("""^play\s+(.+?)(?:\s+on\s+(spotify|youtube music|youtube))?$""").find(t) ?: return null
        val q = m.groupValues[1].trim()
        val app = m.groupValues[2]
        val youtube = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=" + enc(q)))

        if (app.isEmpty() && q in setOf("music", "some music", "a song", "something", "my music")) {
            mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
            return AssistantReply(
                "Playing music.",
                Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_MUSIC)
            )
        }
        return when (app) {
            "spotify" -> AssistantReply(
                "Searching Spotify for $q.",
                Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:" + Uri.encode(q))), youtube
            )
            "youtube music" -> AssistantReply(
                "Playing $q on YouTube Music.",
                Intent(Intent.ACTION_VIEW, Uri.parse("https://music.youtube.com/search?q=" + enc(q))), youtube
            )
            "youtube" -> AssistantReply("Playing $q on YouTube.", youtube)
            else -> AssistantReply(
                "Playing $q.",
                Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
                    .putExtra(SearchManager.QUERY, q)
                    .putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*"),
                youtube
            )
        }
    }

    // ---------------- Settings panels ----------------

    private fun settings(t: String): AssistantReply? {
        return when {
            Regex("""\b(wi-?fi|wireless|internet)\b""").containsMatchIn(t) && Regex("""(turn|switch|open|enable|disable|settings|connect|on|off)""").containsMatchIn(t) ->
                AssistantReply(
                    "Android doesn't let apps switch Wi-Fi directly, so I've opened the Wi-Fi controls.",
                    if (Build.VERSION.SDK_INT >= 29) Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY) else Intent(Settings.ACTION_WIFI_SETTINGS),
                    Intent(Settings.ACTION_WIFI_SETTINGS)
                )
            t.contains("bluetooth") ->
                AssistantReply("Opening Bluetooth settings.", Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            Regex("""\b(brightness|display settings)\b""").containsMatchIn(t) ->
                AssistantReply("Opening display settings.", Intent(Settings.ACTION_DISPLAY_SETTINGS))
            Regex("""^(open )?(the )?(phone )?settings$""").matches(t) ->
                AssistantReply("Opening settings.", Intent(Settings.ACTION_SETTINGS))
            else -> null
        }
    }

    // ---------------- Open any installed app ----------------

    private fun launcherApps(): List<ResolveInfo> {
        val pm = ctx.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return if (Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
    }

    private fun openApp(t: String): AssistantReply? {
        val m = Regex("""^(?:open|launch|start|run)\s+(?:the\s+|my\s+)?(.+?)(?:\s+app)?$""").find(t) ?: return null
        val wanted = m.groupValues[1].replace(" ", "")
        val pm = ctx.packageManager
        val apps = launcherApps().map { it to it.loadLabel(pm).toString() }
        fun key(s: String) = s.lowercase(Locale.ROOT).replace(" ", "")
        val match = apps.firstOrNull { key(it.second) == wanted }
            ?: apps.firstOrNull { key(it.second).startsWith(wanted) }
            ?: apps.firstOrNull { key(it.second).contains(wanted) }
            ?: return AssistantReply("I couldn't find an app called ${m.groupValues[1]}.")
        val launch = pm.getLaunchIntentForPackage(match.first.activityInfo.packageName)
            ?: return AssistantReply("I can't open ${match.second}.")
        return AssistantReply("Opening ${match.second}.", launch)
    }

    // ---------------- Web search ----------------

    private fun search(t: String): AssistantReply? {
        val m = Regex("""^(?:search(?: the web| google| online| the internet)?(?: for)?|google|look up|bing)\s+(.+)$""").find(t) ?: return null
        return webSearch(m.groupValues[1])
    }

    private fun webSearch(q: String): AssistantReply = AssistantReply(
        "Here's what I found for $q.",
        Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, q),
        Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + enc(q)))
    )

    // ---------------- Calculator ----------------

    private fun math(t: String): AssistantReply? {
        val e = t.replace(Regex("""^(what is|calculate|how much is|compute|solve)\s+"""), "").replace(",", "").trim()

        Regex("""^(?:the )?square root of (-?[\d.]+)$""").find(e)?.let {
            val n = it.groupValues[1].toDoubleOrNull() ?: return null
            if (n < 0) return AssistantReply("I can't take the square root of a negative number.")
            return AssistantReply("The square root of ${fmtNum(n)} is ${fmtNum(sqrt(n))}.")
        }
        Regex("""^([\d.]+)\s*(?:percent|%) of ([\d.]+)$""").find(e)?.let {
            val p = it.groupValues[1].toDoubleOrNull() ?: return null
            val n = it.groupValues[2].toDoubleOrNull() ?: return null
            return AssistantReply("${fmtNum(p)} percent of ${fmtNum(n)} is ${fmtNum(p * n / 100)}.")
        }
        Regex("""^(-?[\d.]+) (squared|cubed)$""").find(e)?.let {
            val n = it.groupValues[1].toDoubleOrNull() ?: return null
            val r = if (it.groupValues[2] == "squared") n * n else n * n * n
            return AssistantReply("${fmtNum(n)} ${it.groupValues[2]} is ${fmtNum(r)}.")
        }
        val m = Regex("""^(-?[\d.]+)\s*(plus|\+|minus|-|−|times|x|×|\*|multiplied by|divided by|/|÷|over|to the power of|\^)\s*(-?[\d.]+)$""").find(e)
            ?: return null
        val a = m.groupValues[1].toDoubleOrNull() ?: return null
        val b = m.groupValues[3].toDoubleOrNull() ?: return null
        val (word, result) = when (m.groupValues[2]) {
            "plus", "+" -> "plus" to a + b
            "minus", "-", "−" -> "minus" to a - b
            "times", "x", "×", "*", "multiplied by" -> "times" to a * b
            "divided by", "/", "÷", "over" -> {
                if (b == 0.0) return AssistantReply("You can't divide by zero.")
                "divided by" to a / b
            }
            else -> "to the power of" to Math.pow(a, b)
        }
        return AssistantReply("${fmtNum(a)} $word ${fmtNum(b)} is ${fmtNum(result)}.")
    }

    // ---------------- General knowledge (Wikipedia) ----------------

    private suspend fun wiki(t: String): AssistantReply? {
        val patterns = listOf(
            """^(?:who|what) (?:is|was|are|were) (?:an? |the )?(.+)$""",
            """^tell me (?:something )?about (?:an? |the )?(.+)$""",
            """^(?:what do you know about|define|definition of|meaning of|search wikipedia for|wikipedia) (.+)$"""
        )
        val q = patterns.firstNotNullOfOrNull { Regex(it).find(t)?.groupValues?.get(1) } ?: return null
        return wikipedia(q) ?: fallback(q)
    }

    private fun firstSentences(text: String, n: Int): String =
        text.split(Regex("""(?<=[.!?])\s+""")).take(n).joinToString(" ")

    private suspend fun wikipedia(q: String): AssistantReply? = withContext(Dispatchers.IO) {
        try {
            val search = JSONArray(Http.get("https://en.wikipedia.org/w/api.php?action=opensearch&limit=1&namespace=0&format=json&search=" + enc(q)))
            val titles = search.getJSONArray(1)
            if (titles.length() == 0) return@withContext null
            val title = titles.getString(0)
            val summary = JSONObject(
                Http.get("https://en.wikipedia.org/api/rest_v1/page/summary/" + enc(title.replace(' ', '_')).replace("+", "%20"))
            )
            val extract = summary.optString("extract")
            if (extract.isBlank()) return@withContext null
            AssistantReply("According to Wikipedia: ${firstSentences(extract, 2)}")
        } catch (e: Exception) {
            null
        }
    }

    // ---------------- Fallback ----------------

    private fun fallback(original: String): AssistantReply {
        pendingSearch = original
        return AssistantReply("I'm not sure about that. Do you want me to search the web for \"$original\"?", expectReply = true)
    }
}
