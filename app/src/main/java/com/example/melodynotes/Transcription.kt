package com.example.melodynotes

import kotlin.math.*

// One tick = one eighth note. pitch is a MIDI note number; null is a rest.
data class Event(val pitch: Int?, val ticks: Int)
data class Score(val bpm: Int, val events: List<Event>)
data class Spelling(val letter: Char, val sharp: Boolean, val octave: Int) {
    val staffStep: Int get() = octave * 7 + ("CDEFGAB".indexOf(letter)) - 30 // E4 = 0
}
data class Glyph(val event: Int, val pitch: Int?, val ticks: Int, val at: Int,
                 val tieIn: Boolean, val tieOut: Boolean)

object Transcription {
    const val RATE = 16000
    const val LOW = 40  // E2
    const val HIGH = 84 // C6
    private const val HOP = 160  // 10 ms original PCM
    private const val HALF = 256 // 64-ms window after decimation
    private const val MAX_LAG = 108
    private const val COMPARE = 2 * HALF - MAX_LAG

    fun frequency(pitch: Int) = 440.0 * 2.0.pow((pitch - 69) / 12.0)
    fun spelling(pitch: Int) = Spelling("CCDDEFFGGAAB"[pitch % 12],
        pitch % 12 in listOf(1, 3, 6, 8, 10), pitch / 12 - 1)
    fun type(ticks: Int) = when (ticks) { 8 -> "whole"; 4 -> "half"; 2 -> "quarter"; else -> "eighth" }

    fun analyze(pcm: ShortArray, bpm: Int): Score {
        require(bpm in 40..220)
        // Average adjacent samples before decimation. No dependence on Android audio APIs.
        val signal = FloatArray(pcm.size / 2) { (pcm[2*it] + pcm[2*it+1]) / 65536f }
        val span = (pcm.size + HOP - 1) / HOP
        val yin = DoubleArray(MAX_LAG + 1)
        val window = FloatArray(HALF * 2)
        val frames = IntArray(span) { frame ->
            val offset = (frame * HOP + HOP / 2) / 2 - HALF
            for (i in window.indices) window[i] = signal.getOrElse(offset + i) { 0f }
            pitch(window, yin)
        }
        val cleaned = frames.copyOf()
        for (i in 1 until frames.lastIndex) {
            if (frames[i - 1] == frames[i + 1]) cleaned[i] = frames[i - 1]
        }
        var i = 0
        while (i < cleaned.size) {
            val start = i++
            while (i < cleaned.size && cleaned[i] == cleaned[start]) i++
            if (cleaned[start] >= 0 && i - start < 5) cleaned.fill(-1, start, i)
        }
        val result = mutableListOf<Event>()
        val tickLen = 30.0 / bpm
        i = 0
        while (i < cleaned.size) {
            val start = i++
            while (i < cleaned.size && cleaned[i] == cleaned[start]) i++
            val from = (start * HOP.toDouble() / RATE / tickLen).roundToInt()
            val end = (min(pcm.size, i * HOP).toDouble() / RATE / tickLen).roundToInt()
            if (end <= from) continue
            val note = cleaned[start].takeIf { it >= 0 }
            if (note == null && result.lastOrNull()?.let { it.pitch == null } == true) {
                result[result.lastIndex] = Event(null, result.last().ticks + end - from)
            } else result += Event(note, end - from)
        }
        while (result.isNotEmpty() && result.last().pitch == null) result.removeAt(result.lastIndex)
        return Score(bpm, result)
    }

    private fun pitch(x: FloatArray, d: DoubleArray): Int {
        var sum = 0.0; var energy = 0.0
        for (v in x) { sum += v; energy += v.toDouble() * v }
        if (energy / x.size - (sum / x.size).pow(2) < 0.003.pow(2)) return -1
        var cumulative = 0.0
        d[0] = 1.0
        for (lag in 1..MAX_LAG) {
            var diff = 0.0
            for (k in 0 until COMPARE) {
                val delta = x[k] - x[k + lag]
                diff += delta * delta
            }
            cumulative += diff
            d[lag] = if (cumulative > 1e-12) diff * lag / cumulative else 1.0
        }
        var lag = 6
        while (lag < MAX_LAG && d[lag] >= 0.14) lag++
        if (lag == MAX_LAG) return -1
        while (lag < MAX_LAG && d[lag + 1] < d[lag]) lag++
        val a = d[lag - 1]; val b = d[lag]; val c = d[min(lag + 1, MAX_LAG)]
        val curvature = a - 2 * b + c
        val delta = if (lag < MAX_LAG && abs(curvature) > 1e-9) ((a - c) / (2 * curvature)).coerceIn(-0.5, 0.5) else 0.0
        val hz = (RATE / 2.0) / (lag + delta)
        val midi = (69 + 12 * log2(hz / 440)).roundToInt()
        return if (midi in LOW..HIGH) midi else -1
    }

    // Split durations on appropriate metrical boundaries; ties keep one attack per event.
    // Optionally complete the final bar for MusicXML export.
    fun glyphs(score: Score, pad: Boolean = false): List<Glyph> {
        val output = mutableListOf<Glyph>()
        var at = 0
        fun add(id: Int, event: Event) {
            var left = event.ticks
            while (left > 0) {
                val remainingInBar = 8 - at % 8
                val dur = listOf(8, 4, 2, 1).first { it <= left && it <= remainingInBar && at % it == 0 }
                output += Glyph(id, event.pitch, dur, at, event.pitch != null && left < event.ticks,
                    event.pitch != null && dur < left)
                at += dur
                left -= dur
            }
        }
        score.events.forEachIndexed(::add)
        if (pad && at % 8 != 0) add(-1, Event(null, 8 - at % 8))
        return output
    }

    fun musicXml(score: Score): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8"?>
<score-partwise version="4.0"><part-list><score-part id="P1"><part-name>Melody</part-name></score-part></part-list><part id="P1">""")
        for ((bar, notes) in glyphs(score, pad = true).groupBy { it.at / 8 }) {
            append("\n<measure number=\"${bar + 1}\">")
            if (bar == 0) {
                append("<attributes><divisions>2</divisions><key><fifths>0</fifths></key><time><beats>4</beats><beat-type>4</beat-type></time><clef><sign>G</sign><line>2</line></clef></attributes>")
                append("<direction><direction-type><metronome><beat-unit>quarter</beat-unit><per-minute>${score.bpm}</per-minute></metronome></direction-type><sound tempo=\"${score.bpm}\"/></direction>")
            }
            for (g in notes) {
                append("\n<note>")
                if (g.pitch == null) append("<rest/>") else {
                    val s = spelling(g.pitch)
                    append("<pitch><step>${s.letter}</step>")
                    if (s.sharp) append("<alter>1</alter>")
                    append("<octave>${s.octave}</octave></pitch>")
                }
                append("<duration>${g.ticks}</duration>")
                if (g.tieIn) append("<tie type=\"stop\"/>")
                if (g.tieOut) append("<tie type=\"start\"/>")
                append("<type>${type(g.ticks)}</type>")
                if (g.tieIn || g.tieOut) {
                    append("<notations>")
                    if (g.tieIn) append("<tied type=\"stop\"/>")
                    if (g.tieOut) append("<tied type=\"start\"/>")
                    append("</notations>")
                }
                append("</note>")
            }
            append("\n</measure>")
        }
        append("\n</part></score-partwise>\n")
    }
}
