package com.example.melodynotes

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.*
import kotlin.math.*

class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private var dots: Runnable? = null
    private var tone: ToneGenerator? = null
    @Volatile private var recording = false
    @Volatile private var playback = 0
    private var playing = false
    private var busy = false
    private var score = Score(100, emptyList())
    private var selected = -1
    private var export: String? = null
    private lateinit var status: TextView
    private lateinit var tempo: TextView
    private lateinit var beat: TextView
    private lateinit var selection: TextView
    private lateinit var bpm: SeekBar
    private lateinit var metro: Switch
    private lateinit var sound: Switch
    private lateinit var record: Button
    private lateinit var play: Button
    private lateinit var save: Button
    private lateinit var changes: List<Button>
    private lateinit var staff: Staff

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (state != null) {
            val pitches = state.getIntArray("pitches") ?: intArrayOf()
            val durations = state.getIntArray("durations") ?: intArrayOf()
            score = Score(state.getInt("scoreBpm", 100), pitches.indices.map {
                Event(pitches[it].takeIf { p -> p >= 0 }, durations[it])
            })
            export = state.getString("export")
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(20))
        }
        val outer = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            addView(body)
            setOnApplyWindowInsetsListener { view, insets ->
                @Suppress("DEPRECATION")
                view.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                insets
            }
        }
        setContentView(outer)
        fun label(text: String, size: Float = 16f) = TextView(this).apply {
            this.text = text; textSize = size
            setPadding(0, dp(6), 0, dp(6))
            body.addView(this)
        }
        fun button(text: String, host: LinearLayout = body, click: () -> Unit) = Button(this).apply {
            this.text = text; setAllCaps(false); setSingleLine(false)
            setOnClickListener { click() }
            if (host == body) host.addView(this) else host.addView(this, LinearLayout.LayoutParams(0, -2, 1f))
        }
        fun row() = LinearLayout(this).also { body.addView(it) }
        label("Мелодия в ноты", 27f)
        label("Напойте или сыграйте одну мелодию. После остановки появятся ноты.")
        tempo = label("")
        bpm = SeekBar(this).apply {
            max = 180; progress = state?.getInt("bpm", 100)?.minus(40) ?: 60
            contentDescription = "Темп записи"
            body.addView(this)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(v: SeekBar, p: Int, fromUser: Boolean) { updateTempo() }
                override fun onStartTrackingTouch(v: SeekBar) {}
                override fun onStopTrackingTouch(v: SeekBar) {}
            })
        }
        updateTempo()
        metro = Switch(this).apply {
            text = "Метроном при записи · 4/4"; isChecked = state?.getBoolean("metro", true) ?: true
            body.addView(this)
        }
        sound = Switch(this).apply {
            text = "Звуковой щелчок (с наушниками)"; isChecked = state?.getBoolean("sound") ?: false
            body.addView(this)
        }
        beat = label("○   ○   ○   ○", 21f)
        record = button("Записать") { if (recording) stopCapture() else requestCapture() }
        status = label(if (score.events.isEmpty()) "Максимум 30 секунд за запись." else "Нажмите на ноту, чтобы её изменить.")
        val scroll = HorizontalScrollView(this).apply { isFillViewport = true }
        staff = Staff(this) { selected = it; refresh() }
        scroll.addView(staff, FrameLayout.LayoutParams(-2, dp(300)))
        body.addView(scroll, LinearLayout.LayoutParams(-1, dp(300)))
        selection = label("")
        val editPitch = row(); val editTime = row()
        changes = listOf(
            button("Нота −½ тона", editPitch) { edit(-1, 0) }, button("Нота +½ тона", editPitch) { edit(1, 0) },
            button("Длина −⅛", editTime) { edit(0, -1) }, button("Длина +⅛", editTime) { edit(0, 1) },
            button("Нота ↔ пауза") {
                val e = score.events.getOrNull(selected) ?: return@button
                replace(e.copy(pitch = if (e.pitch == null) 60 else null))
            }
        )
        play = button("Воспроизвести") { if (playing) stopPlaying() else startPlaying() }
        save = button("Сохранить MusicXML") { saveXml() }
        refresh()
    }

    private fun updateTempo() { tempo.text = "Темп новой записи: ${40 + bpm.progress} BPM" }

    private fun refresh() {
        record.text = if (recording) "Стоп" else "Записать"
        record.isEnabled = recording || (!busy && !playing)
        bpm.isEnabled = !busy
        metro.isEnabled = !busy
        sound.isEnabled = !busy && metro.isChecked
        metro.setOnCheckedChangeListener { _, enabled -> sound.isEnabled = enabled && !busy }
        play.isEnabled = score.events.isNotEmpty() && !busy
        play.text = if (playing) "Остановить воспроизведение" else "Воспроизвести · ${score.bpm} BPM"
        save.isEnabled = score.events.isNotEmpty() && !busy && !playing
        val event = score.events.getOrNull(selected)
        changes.forEachIndexed { i, b -> b.isEnabled = !busy && !playing && event != null && (i >= 2 || event.pitch != null) }
        selection.text = when {
            event == null -> "Нажмите на ноту или паузу для правки."
            event.pitch == null -> "Пауза · ${event.ticks}/8"
            else -> Transcription.spelling(event.pitch).let {
                "${it.letter}${if (it.sharp) "♯" else ""}${it.octave} · ${event.ticks}/8"
            }
        }
        staff.update(score, selected)
    }

    private fun edit(semitones: Int, ticks: Int) {
        val event = score.events.getOrNull(selected) ?: return
        replace(Event(event.pitch?.let { (it + semitones).coerceIn(Transcription.LOW, Transcription.HIGH) },
            (event.ticks + ticks).coerceIn(1, 32.coerceAtLeast(event.ticks))))
    }

    private fun replace(event: Event) {
        val edited = score.events.toMutableList().also { it[selected] = event }
        if (edited.sumOf { it.ticks } > 512) return
        score = score.copy(events = edited)
        refresh()
    }

    private fun requestCapture() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 11)
        } else capture()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grants: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grants)
        if (requestCode != 11) return
        if (grants.firstOrNull() == PackageManager.PERMISSION_GRANTED) capture()
        else status.text = "Без разрешения на микрофон запись недоступна."
    }

    @Suppress("MissingPermission")
    private fun capture() {
        if (busy || playing) return
        val rate = Transcription.RATE
        val recordBpm = 40 + bpm.progress
        val metronome = metro.isChecked
        val clicks = metronome && sound.isChecked
        busy = true; recording = true
        status.text = "Подготовка микрофона…"
        refresh()
        Thread {
            var mic: AudioRecord? = null
            val pcm = ShortArray(rate * 30)
            var count = 0
            try {
                val minSize = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                check(minSize > 0)
                val audio = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minSize, 4096) * 2)
                mic = audio
                check(audio.state == AudioRecord.STATE_INITIALIZED)
                if (recording) {
                    audio.startRecording()
                    check(audio.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                    val origin = SystemClock.uptimeMillis()
                    ui.post {
                        if (!isDestroyed && recording) {
                            status.text = "Идёт запись…"
                            if (metronome) startBeat(origin, recordBpm, clicks)
                        }
                    }
                    while (recording && count < pcm.size) {
                        val n = audio.read(pcm, count, minOf(320, pcm.size - count))
                        check(n >= 0)
                        count += n
                    }
                }
                if (audio.recordingState == AudioRecord.RECORDSTATE_RECORDING) audio.stop()
                audio.release(); mic = null
                recording = false
                ui.post { if (!isDestroyed) stopCapture() }
                val detected = Transcription.analyze(pcm.copyOf(count), recordBpm)
                ui.post {
                    if (!isDestroyed) {
                        busy = false
                        if (detected.events.isNotEmpty()) {
                            score = detected; selected = -1
                            status.text = "Распознано нот: ${detected.events.count { it.pitch != null }}. Проверьте результат."
                        } else status.text = "Нот не найдено. Попробуйте ближе к микрофону, в тишине."
                        refresh()
                    }
                }
            } catch (_: Exception) {
                recording = false
                ui.post {
                    if (!isDestroyed) {
                        stopBeat(); busy = false
                        status.text = "Не удалось записать звук. Проверьте доступ к микрофону."
                        refresh()
                    }
                }
            } finally { mic?.release() }
        }.start()
    }

    private fun stopCapture() {
        recording = false
        stopBeat()
        if (busy) status.text = "Распознаю мелодию…"
        refresh()
    }

    private fun startBeat(origin: Long, tempo: Int, withSound: Boolean) {
        stopBeat()
        if (withSound) tone = runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 38) }.getOrNull()
        val period = 60_000.0 / tempo
        val clock = object : Runnable {
            override fun run() {
                if (!recording) return
                val n = floor((SystemClock.uptimeMillis() - origin + 0.6) / period).toInt().coerceAtLeast(0)
                beat.text = (0..3).joinToString("   ") { if (it == n % 4) "●" else "○" }
                tone?.startTone(if (n % 4 == 0) ToneGenerator.TONE_PROP_ACK else ToneGenerator.TONE_PROP_BEEP, 32)
                ui.postAtTime(this, maxOf(SystemClock.uptimeMillis() + 1, origin + ceil((n+1) * period).toLong()))
            }
        }
        dots = clock; clock.run()
    }

    private fun stopBeat() {
        dots?.let { ui.removeCallbacks(it) }; dots = null
        tone?.release(); tone = null
        beat.text = "○   ○   ○   ○"
    }

    private fun startPlaying() {
        val snapshot = score
        val token = ++playback
        playing = true; refresh()
        Thread {
            var player: AudioTrack? = null
            var error = false
            try {
                val rate = 22050
                val minSize = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                check(minSize > 0)
                val track = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(maxOf(minSize, 2048)).setTransferMode(AudioTrack.MODE_STREAM).build()
                player = track
                check(track.state == AudioTrack.STATE_INITIALIZED)
                track.play()
                val buffer = ShortArray(512)
                var tick = 0
                var sent = 0
                for (event in snapshot.events) {
                    val length = ((tick + event.ticks) * 30.0 * rate / snapshot.bpm).roundToInt() - sent
                    val frequency = event.pitch?.let(Transcription::frequency) ?: 0.0
                    var offset = 0
                    while (offset < length && playback == token) {
                        val n = minOf(length - offset, buffer.size)
                        for (i in 0 until n) {
                            val at = offset + i
                            val phi = 2 * PI * frequency * at / rate
                            val envelope = minOf(1.0, at / 130.0, (length - at - 1) / 260.0)
                            buffer[i] = ((sin(phi) + 0.15 * sin(2 * phi)) * envelope * 8500).toInt().toShort()
                        }
                        val wrote = track.write(buffer, 0, n)
                        check(wrote > 0)
                        offset += wrote
                    }
                    if (playback != token) break
                    sent += length; tick += event.ticks
                }
                val deadline = SystemClock.uptimeMillis() + 1500
                while (playback == token && track.playbackHeadPosition < sent && SystemClock.uptimeMillis() < deadline) Thread.sleep(10)
                if (playback != token) { track.pause(); track.flush() }
            } catch (_: Exception) { error = true }
            finally {
                player?.release()
                ui.post {
                    if (!isDestroyed) {
                        playing = false
                        if (error && playback == token) status.text = "Не удалось воспроизвести ноты."
                        refresh()
                    }
                }
            }
        }.start()
    }

    private fun stopPlaying() { if (playing) ++playback }

    private fun saveXml() {
        export = Transcription.musicXml(score)
        try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/vnd.recordare.musicxml+xml"
                putExtra(Intent.EXTRA_TITLE, "melody.musicxml")
            }, 12)
        } catch (_: Exception) { export = null; status.text = "Не удалось открыть выбор файла." }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 12) return
        val xml = export.also { export = null } ?: return
        val uri = if (resultCode == RESULT_OK) data?.data else null
        if (uri == null) return
        Thread {
            val ok = runCatching { checkNotNull(contentResolver.openOutputStream(uri, "wt")).use { it.write(xml.toByteArray(Charsets.UTF_8)) } }.isSuccess
            ui.post { if (!isDestroyed) status.text = if (ok) "MusicXML сохранён." else "Не удалось сохранить MusicXML." }
        }.start()
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putIntArray("pitches", score.events.map { it.pitch ?: -1 }.toIntArray())
        out.putIntArray("durations", score.events.map { it.ticks }.toIntArray())
        out.putInt("scoreBpm", score.bpm); out.putInt("bpm", 40 + bpm.progress)
        out.putBoolean("metro", metro.isChecked); out.putBoolean("sound", sound.isChecked)
        out.putString("export", export)
    }

    override fun onStop() {
        if (recording) stopCapture() else stopBeat()
        stopPlaying()
        super.onStop()
    }
}

private class Staff(context: Context, val onChoose: (Int) -> Unit) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val scale = resources.displayMetrics.density
    private val ink = Color.rgb(36, 45, 63)
    private val accent = Color.rgb(24, 96, 192)
    private var selected = -1
    private var symbols: List<Glyph> = emptyList()
    private val steps = 48f
    private fun x(tick: Int) = 92f + tick * steps
    private fun y(step: Int) = 158f - step * 6f

    init { isClickable = true; contentDescription = "Нотный стан" }

    fun update(score: Score, selected: Int) {
        val values = Transcription.glyphs(score)
        if (values != symbols) { symbols = values; requestLayout() }
        this.selected = selected
        invalidate()
    }

    override fun onMeasure(w: Int, h: Int) {
        val ticks = symbols.lastOrNull()?.let { it.at + it.ticks } ?: 4
        setMeasuredDimension(resolveSize(((x(ticks) + 12) * scale).roundToInt(), w),
            resolveSize((300 * scale).roundToInt(), h))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.save(); canvas.scale(scale, scale)
        val end = width / scale - 12f
        canvas.drawColor(Color.rgb(247, 249, 253))
        paint.color = ink; paint.strokeWidth = 1.2f
        for (line in 0..4) canvas.drawLine(12f, y(line * 2), end, y(line * 2), paint)
        paint.textSize = 43f
        val clef = "\uD834\uDD1E"
        if (paint.hasGlyph(clef)) canvas.drawText(clef, 17f, 152f, paint)
        else { paint.textSize = 23f; canvas.drawText("G", 20f, 151f, paint) }
        paint.textSize = 17f
        canvas.drawText("4", 48f, y(5), paint); canvas.drawText("4", 48f, y(2) + 4, paint)
        val accidentals = mutableMapOf<Int, Boolean>()
        for (g in symbols) {
            val px = x(g.at)
            paint.color = ink
            if (g.at % 8 == 0) {
                accidentals.clear()
                canvas.drawLine(px - 24, y(8), px - 24, y(0), paint)
                paint.textSize = 11f; canvas.drawText("${g.at / 8 + 1}", px - 20, y(8) - 6, paint)
            }
            if (selected == g.event) {
                paint.color = Color.rgb(220, 235, 255)
                canvas.drawRoundRect(px - 20, 10f, px + 21, 289f, 8f, 8f, paint)
            }
            paint.color = if (selected == g.event) accent else ink
            val pitch = g.pitch
            if (pitch == null) {
                val restGlyph = when(g.ticks) { 8 -> "\uD834\uDD3B"; 4 -> "\uD834\uDD3C"; 2 -> "\uD834\uDD3D"; else -> "\uD834\uDD3E" }
                paint.textSize = 27f
                if (g.ticks >= 4) {
                    val top = if (g.ticks == 8) y(6) else y(4)-4
                    canvas.drawRect(px-5, top, px+5, top+4, paint)
                } else if (paint.hasGlyph(restGlyph)) canvas.drawText(restGlyph, px - 6, y(2) + 6, paint)
                else { paint.textSize = 13f; canvas.drawText("П${g.ticks}/8", px - 13, y(4) + 5, paint) }
                continue
            }
            val spelling = Transcription.spelling(pitch)
            val s = spelling.staffStep; val py = y(s)
            for (line in -2 downTo s step 2) canvas.drawLine(px-10, y(line), px+10, y(line), paint)
            for (line in 10..s step 2) canvas.drawLine(px-10, y(line), px+10, y(line), paint)
            if (!g.tieIn && spelling.sharp != (accidentals[s] ?: false)) {
                paint.textSize = 17f
                canvas.drawText(if (spelling.sharp) "♯" else "♮", px - 19, py + 5, paint)
            }
            if (!g.tieIn) accidentals[s] = spelling.sharp
            paint.style = if (g.ticks >= 4) Paint.Style.STROKE else Paint.Style.FILL
            paint.strokeWidth = 1.5f
            canvas.save(); canvas.rotate(-15f, px, py)
            canvas.drawOval(px-6.4f, py-3.8f, px+6.4f, py+3.8f, paint)
            canvas.restore()
            paint.style = Paint.Style.FILL
            if (g.ticks < 8) {
                val up = s < 4
                val stemX = px + if (up) 5.7f else -5.7f
                val stemY = py + if (up) -30f else 30f
                canvas.drawLine(stemX, py, stemX, stemY, paint)
                if (g.ticks == 1) {
                    val dir = if (up) 1 else -1
                    val flag = Path().apply {
                        moveTo(stemX, stemY)
                        cubicTo(stemX + 3, stemY + 7 * dir, stemX + 14, stemY + 7 * dir, stemX + 9, stemY + 17 * dir)
                    }
                    paint.style = Paint.Style.STROKE
                    canvas.drawPath(flag, paint)
                    paint.style = Paint.Style.FILL
                }
            }
            if (g.tieOut) {
                val next = x(g.at + g.ticks)
                val tie = Path().apply {
                    moveTo(px + 5, py + 8); quadTo((px + next) / 2, py + 25, next - 5, py + 8)
                }
                paint.style = Paint.Style.STROKE; canvas.drawPath(tie, paint); paint.style = Paint.Style.FILL
            }
        }
        canvas.restore()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> return true
            MotionEvent.ACTION_UP -> {
                performClick()
                val px = event.x / scale
                symbols.minByOrNull { abs(x(it.at) - px) }?.takeIf { abs(x(it.at) - px) < steps / 2 }?.let { onChoose(it.event) }
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }
}
