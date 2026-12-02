package com.nova.assistant

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.SpeechRecognizer
import android.text.InputType
import android.view.Menu
import android.view.MenuItem
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity(), VoiceManager.Listener {

    private lateinit var store: Store
    private lateinit var voice: VoiceManager
    private lateinit var processor: CommandProcessor
    private val adapter = ChatAdapter()

    private lateinit var chatList: RecyclerView
    private lateinit var statusText: TextView
    private lateinit var micFab: FloatingActionButton
    private lateinit var inputText: EditText
    private lateinit var handsFreeSwitch: MaterialSwitch
    private val handler = Handler(Looper.getMainLooper())

    /** true = the next thing heard is a command (no wake word needed). */
    private var directMode = false
    /** true while Nova is thinking/speaking. */
    private var busy = false
    private var pendingReply: AssistantReply? = null
    private var listenWhenReady = false
    private var wakeRegex = Regex("nova")

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result[Manifest.permission.RECORD_AUDIO] == false) {
                addBot("I need microphone permission to hear you. You can still type commands below.")
            } else {
                afterPermissions()
            }
        }

    // ---------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        setSupportActionBar(findViewById<MaterialToolbar>(R.id.toolbar))

        store = Store(this)
        voice = VoiceManager(this, this).also { it.speechRate = store.speechRate }
        processor = CommandProcessor(this, store)
        updateWakeRegex()

        chatList = findViewById(R.id.chatList)
        statusText = findViewById(R.id.statusText)
        micFab = findViewById(R.id.micFab)
        inputText = findViewById(R.id.inputText)
        handsFreeSwitch = findViewById(R.id.handsFreeSwitch)

        chatList.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        chatList.adapter = adapter

        micFab.setOnClickListener {
            if (voice.isListening && directMode) {
                voice.stopListening()
                directMode = false
                setIdle()
                if (store.handsFree) scheduleHandsFree(300)
            } else {
                listenForCommand()
            }
        }
        findViewById<ImageButton>(R.id.sendButton).setOnClickListener { submitTyped() }
        inputText.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) { submitTyped(); true } else false
        }

        handsFreeSwitch.isChecked = store.handsFree
        handsFreeSwitch.setOnCheckedChangeListener { _, on ->
            store.handsFree = on
            if (on) startHandsFree() else stopHandsFree()
        }

        addBot(getString(R.string.welcome, wakeName()))
        listenWhenReady = isAssistIntent(intent)
        requestNeededPermissions()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (isAssistIntent(intent)) listenForCommand()
    }

    override fun onResume() {
        super.onResume()
        if (store.handsFree && hasMic() && !busy && !voice.isListening) startHandsFree()
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacksAndMessages(null)
        if (voice.isListening) voice.stopListening()
        directMode = false
        micIdle()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        voice.destroy()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------
    // Permissions
    // ---------------------------------------------------------------------

    private fun hasMic() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestNeededPermissions() {
        val wanted = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.CALL_PHONE
        )
        if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
        val missing = wanted.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) afterPermissions() else permissionLauncher.launch(missing.toTypedArray())
    }

    private fun afterPermissions() {
        if (listenWhenReady) {
            listenWhenReady = false
            listenForCommand()
        } else if (store.handsFree) {
            startHandsFree()
        }
    }

    private fun isAssistIntent(i: Intent?) =
        i?.action == Intent.ACTION_ASSIST || i?.action == Intent.ACTION_VOICE_COMMAND

    // ---------------------------------------------------------------------
    // Listening modes
    // ---------------------------------------------------------------------

    private fun wakeName() = store.wakeWord.replaceFirstChar { it.uppercase() }

    private fun updateWakeRegex() {
        wakeRegex = Regex("""\b(?:hey|hi|ok|okay)?\s*""" + Regex.escape(store.wakeWord.lowercase()) + """\b""")
    }

    /** Listen for one command right now (mic button, assist gesture, follow-up question). */
    private fun listenForCommand() {
        if (!hasMic()) { requestNeededPermissions(); return }
        handler.removeCallbacksAndMessages(null)
        if (voice.isListening) voice.stopListening()
        busy = false
        pendingReply = null
        directMode = true
        statusText.text = getString(R.string.listening)
        voice.startListening()
    }

    /** Always-listening mode: waits for "Hey Nova …" while the app is open. */
    private fun startHandsFree() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (!hasMic()) { requestNeededPermissions(); return }
        if (voice.isListening || busy) return
        directMode = false
        statusText.text = getString(R.string.waiting_wake, wakeName())
        voice.startListening()
    }

    private fun stopHandsFree() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        handler.removeCallbacksAndMessages(null)
        voice.stopListening()
        directMode = false
        setIdle()
    }

    private fun scheduleHandsFree(delayMs: Long) {
        handler.postDelayed({
            if (store.handsFree && !busy && !voice.isListening &&
                lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            ) startHandsFree()
        }, delayMs)
    }

    private fun setIdle() {
        micIdle()
        statusText.text = if (store.handsFree) getString(R.string.waiting_wake, wakeName())
        else getString(R.string.tap_to_talk)
    }

    private fun micActive() {
        micFab.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.mic_listening))
    }

    private fun micIdle() {
        micFab.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.mic_idle))
        micFab.scaleX = 1f
        micFab.scaleY = 1f
    }

    // ---------------------------------------------------------------------
    // VoiceManager.Listener
    // ---------------------------------------------------------------------

    override fun onListeningStarted() {
        if (directMode) {
            micActive()
            statusText.text = getString(R.string.listening)
        } else {
            statusText.text = getString(R.string.waiting_wake, wakeName())
        }
    }

    override fun onLevel(rms: Float) {
        if (!directMode) return
        val scale = 1f + (rms.coerceIn(0f, 10f) / 25f)
        micFab.scaleX = scale
        micFab.scaleY = scale
    }

    override fun onPartial(text: String) {
        if (directMode) statusText.text = "“$text”"
    }

    override fun onFinalResult(text: String) {
        micIdle()
        if (directMode) {
            directMode = false
            handleCommand(text)
            return
        }
        // Hands-free: only react if the wake word was said.
        val match = wakeRegex.find(text.lowercase())
        if (match == null) {
            scheduleHandsFree(150)
            return
        }
        val start = (match.range.last + 1).coerceAtMost(text.length)
        val command = text.substring(start).trim().trimStart(',', '.', ' ')
        if (command.isBlank()) {
            busy = true
            pendingReply = AssistantReply("Yes?", expectReply = true)
            statusText.text = getString(R.string.listening)
            voice.speak("Yes?")
        } else {
            handleCommand(command)
        }
    }

    override fun onListenError(code: Int) {
        micIdle()
        val wasDirect = directMode
        directMode = false
        when (code) {
            VoiceManager.ERROR_NOT_AVAILABLE -> { addBot(getString(R.string.no_recognizer)); setIdle(); return }
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> { addBot("Microphone permission is required."); setIdle(); return }
        }
        val noSpeech = code == SpeechRecognizer.ERROR_NO_MATCH || code == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
        val network = code == SpeechRecognizer.ERROR_NETWORK || code == SpeechRecognizer.ERROR_NETWORK_TIMEOUT
        if (wasDirect && network) addBot("Network problem — speech recognition needs an internet connection on this phone.")

        if (store.handsFree) {
            val delay = if (code == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || code == SpeechRecognizer.ERROR_CLIENT) 1000L else 250L
            scheduleHandsFree(delay)
        } else if (wasDirect && noSpeech) {
            statusText.text = getString(R.string.didnt_catch)
        } else {
            setIdle()
        }
    }

    override fun onSpeakingDone() {
        val reply = pendingReply ?: return
        pendingReply = null
        busy = false
        reply.action?.let { launchAction(it, reply.fallback) }
        when {
            reply.expectReply -> listenForCommand()
            store.handsFree -> { setIdle(); scheduleHandsFree(400) }
            else -> setIdle()
        }
    }

    // ---------------------------------------------------------------------
    // Commands
    // ---------------------------------------------------------------------

    private fun submitTyped() {
        val text = inputText.text.toString().trim()
        if (text.isEmpty()) return
        inputText.setText("")
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(inputText.windowToken, 0)
        handleCommand(text)
    }

    private fun handleCommand(text: String) {
        handler.removeCallbacksAndMessages(null)
        busy = true
        if (voice.isListening) voice.stopListening()
        directMode = false
        micIdle()
        addUser(text)
        statusText.text = getString(R.string.thinking)

        lifecycleScope.launch {
            val reply = try {
                processor.handle(text)
            } catch (e: Exception) {
                AssistantReply("Sorry, something went wrong.")
            }
            addBot(reply.speech)
            statusText.text = ""
            pendingReply = reply
            voice.speak(reply.speech)
        }
    }

    private fun launchAction(intent: Intent, fallback: Intent?) {
        try {
            startActivity(intent)
        } catch (e: Exception) {
            if (e !is ActivityNotFoundException && e !is SecurityException) throw e
            try {
                if (fallback != null) startActivity(fallback)
                else addBot("I couldn't find an app on this phone that can do that.")
            } catch (e2: Exception) {
                addBot("I couldn't find an app on this phone that can do that.")
            }
        }
    }

    private fun addUser(text: String) {
        chatList.scrollToPosition(adapter.add(ChatMessage(text, fromUser = true)))
    }

    private fun addBot(text: String) {
        chatList.scrollToPosition(adapter.add(ChatMessage(text, fromUser = false)))
    }

    // ---------------------------------------------------------------------
    // Menu
    // ---------------------------------------------------------------------

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        R.id.action_help -> { handleCommand("help"); true }
        R.id.action_speed -> { showSpeedDialog(); true }
        R.id.action_wake -> { showWakeWordDialog(); true }
        R.id.action_clear -> { adapter.clear(); true }
        else -> super.onOptionsItemSelected(item)
    }

    private fun showSpeedDialog() {
        val labels = arrayOf("Slow", "Normal", "Fast", "Very fast")
        val rates = floatArrayOf(0.8f, 1.0f, 1.25f, 1.5f)
        val current = rates.indices.minByOrNull { kotlin.math.abs(rates[it] - store.speechRate) } ?: 1
        AlertDialog.Builder(this)
            .setTitle("Voice speed")
            .setSingleChoiceItems(labels, current) { dialog, which ->
                store.speechRate = rates[which]
                voice.speechRate = rates[which]
                dialog.dismiss()
                voice.speak("This is my new speaking speed.")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showWakeWordDialog() {
        val field = EditText(this).apply {
            setText(store.wakeWord)
            inputType = InputType.TYPE_CLASS_TEXT
            setSelection(text.length)
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val container = FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(field)
        }
        AlertDialog.Builder(this)
            .setTitle("Wake word")
            .setMessage("Pick a short, distinctive name (one word works best).")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                val word = field.text.toString().trim().lowercase()
                if (Regex("""^[\p{L}]{2,20}$""").matches(word)) {
                    store.wakeWord = word
                    updateWakeRegex()
                    setIdle()
                    Toast.makeText(this, "Now say \"Hey ${wakeName()}\"", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Use one word with letters only.", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
