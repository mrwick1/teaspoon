package dev.mrwick.pdf

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.view.View
import android.view.View.GONE
import android.view.View.VISIBLE
import android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS
import dev.mrwick.pdfium.Pdfium
import dev.mrwick.ui.tell
import java.util.Locale

/**
 * Reads the document aloud with a voice of the phone, paragraph by paragraph, and marks the one that you hear. [panel] has the
 * buttons. The voice must work without the internet, because another voice would send the text to its maker. [ended] runs once,
 * after the last word or when you stop it.
 */
class Aloud(private val activity: Activity, private val pages: PagesView, private val panel: View, private val ended: () -> Unit) {
    private val sound = activity.getSystemService(AudioManager::class.java)
    private val kind = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(kind)
        .setWillPauseWhenDucked(true).setOnAudioFocusChangeListener { if (it < 0) pause() }.build()

    /** Everyone in the room would hear it after you pull out the headphones. */
    private val pulledOut = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = pause()
    }
    private var page = pages.visiblePages.first
    private var parts = emptyList<Paragraph>()
    private var at = 0
    private var said = 0 // How many letters of the paragraph you heard.
    private var turn = 0 // The voice can still tell us something about an old text. It has an old number then.
    private var heard = false // True after the first paragraph.
    private var closed = false
    var playing = false
        private set
    private val voice: TextToSpeech = TextToSpeech(activity.applicationContext) { panel.post { if (!closed) start(it) } }

    init {
        click(R.id.aloud_back) { step(-1) }
        click(R.id.aloud_next) { step(1) }
        click(R.id.aloud_pause) { pause() }
        click(R.id.aloud_go) { play() }
        click(R.id.aloud_stop) { close() }
        activity.registerReceiver(pulledOut, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
    }

    private fun click(id: Int, action: () -> Unit) = panel.findViewById<View>(id).setOnClickListener { action() }

    private fun start(status: Int) {
        val chosen = if (status == TextToSpeech.SUCCESS) offline() else null
        if (chosen == null || voice.setVoice(chosen) != TextToSpeech.SUCCESS) {
            activity.tell(R.string.aloud_no_voice)
            return close()
        }
        voice.setAudioAttributes(kind)
        voice.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            private fun here(id: String, action: (Int) -> Unit) = id.split(' ').map(String::toInt).let { (number, from) ->
                panel.post { if (number == turn) action(from) }
            }

            override fun onStart(id: String) = Unit
            override fun onDone(id: String) { here(id) { if (it < 0) step(1) } }
            override fun onRangeStart(id: String, start: Int, end: Int, frame: Int) { here(id) { if (it >= 0) said = it + start } }
            @Deprecated("Older engines call it.")
            override fun onError(id: String) { here(id) { activity.tell(R.string.aloud_failed); close() } }
        })
        playing = true
        load(1, first = true)
    }

    /** The voice that you chose in the settings of the phone, or else the best one for its language. */
    private fun offline(): Voice? {
        fun good(voice: Voice) = !voice.isNetworkConnectionRequired && KEY_FEATURE_NOT_INSTALLED !in voice.features
        return try {
            voice.voice?.takeIf(::good) ?: voice.voices.orEmpty().filter { good(it) && it.locale.language == Locale.getDefault().language }.maxByOrNull { it.quality }
        } catch (e: RuntimeException) { // Some engines have an error in their list.
            null
        }
    }

    /** Reads the text of [page], or of the next one with text in the direction [by]. The [first] time, it starts at the top of the screen. */
    private fun load(by: Int, first: Boolean = false) {
        val number = ++turn
        val wanted = page
        Pdfium.thread.execute {
            val found = if (closed || pages.closed) emptyList() else paragraphs(Pdfium.text(pages.doc, wanted)).filter { part -> part.text.any(Char::isLetterOrDigit) }
            panel.post {
                if (closed || number != turn) return@post
                val from = if (by < 0) found.size - 1 else if (first) found.indexOfFirst { pages.isSeen(spot(wanted, it)) } else 0
                if (found.isNotEmpty() && from >= 0) {
                    parts = found
                    at = from
                    return@post show()
                }
                if (wanted + by in 0 until pages.count) {
                    page = wanted + by
                    return@post load(by)
                }
                if (by < 0) { // There is no text before this. Start again with the first one.
                    page = 0
                    return@post load(1)
                }
                if (!heard) activity.tell(R.string.aloud_no_text)
                close()
            }
        }
    }

    private fun spot(page: Int, part: Paragraph) = pages.spot(page, part.left, part.top, part.right, part.bottom)

    private fun step(by: Int) {
        voice.stop()
        turn++
        if (at + by in parts.indices) {
            at += by
            return show()
        }
        if (page + by !in 0 until pages.count) {
            if (by > 0) return close()
            return show()
        }
        page += by
        load(by)
    }

    /** Marks the paragraph, and reads it if you did not pause. */
    private fun show() {
        val part = parts[at]
        // If you moved away to look at something, it does not pull you back.
        val follow = pages.reading?.let { (page, old) -> pages.isSeen(spot(page, old)) } ?: true
        pages.reading = page to part
        if (follow) pages.show(spot(page, part))
        said = 0
        heard = true
        if (playing) speak() else update()
    }

    private fun speak() {
        if (sound.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return pause()
        val text = parts[at].text
        voice.stop()
        turn++
        var from = said
        do {
            val most = from + TextToSpeech.getMaxSpeechInputLength() - 1
            // Not in the middle of a word.
            val to = if (most >= text.length) text.length else text.lastIndexOf(' ', most).takeIf { it > from } ?: most
            voice.speak(text.substring(from, to), TextToSpeech.QUEUE_ADD, null, "$turn $from")
            from = to
        } while (from < text.length)
        voice.playSilentUtterance(300, TextToSpeech.QUEUE_ADD, "$turn -1") // Its end is the end of the paragraph.
        update()
    }

    fun pause() {
        if (!playing) return
        playing = false
        turn++
        voice.stop()
        sound.abandonAudioFocusRequest(focus)
        update()
    }

    private fun play() {
        playing = true
        if (parts.isEmpty()) load(1, first = true) else speak()
    }

    private fun update() {
        panel.keepScreenOn = playing
        val go = panel.findViewById<View>(R.id.aloud_go)
        val pause = panel.findViewById<View>(R.id.aloud_pause)
        val (new, old) = if (playing) pause to go else go to pause
        val focused = old.isAccessibilityFocused
        new.visibility = VISIBLE
        old.visibility = GONE
        if (focused) new.performAccessibilityAction(ACTION_ACCESSIBILITY_FOCUS, null) // A screen reader must not lose its place.
    }

    fun close() {
        if (closed) return
        closed = true
        turn++
        voice.stop()
        voice.shutdown()
        sound.abandonAudioFocusRequest(focus)
        activity.unregisterReceiver(pulledOut)
        pages.reading = null
        ended()
    }
}
