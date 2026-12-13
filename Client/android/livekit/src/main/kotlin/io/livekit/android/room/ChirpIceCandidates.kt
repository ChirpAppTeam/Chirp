package io.livekit.android.room

import livekit.org.webrtc.SessionDescription

private val whiteSpace = Regex("[ \t]+")
private val directions = setOf("a=sendrecv", "a=sendonly", "a=recvonly", "a=inactive")

internal fun isUdpCandidate(candidate: String): Boolean {
    if (candidate.any { it == '\n' || it == '\r' || it == '\u0000' }) return false
    val tokens = candidate.trim().split(whiteSpace, limit = 9)
    if (tokens.size < 8 || !tokens[2].equals("udp", true)) return false
    val label = tokens[0].removePrefix("a=")
    return label.startsWith("candidate:", true) && label.length > "candidate:".length &&
        tokens[1].toIntOrNull() in 1..256 && tokens[3].toUIntOrNull() != null &&
        tokens[5].toIntOrNull() in 1..65535 && tokens[6].equals("typ", true)
}

// Apply the UDP restriction to both offers and answers. Only adjust an SFU answer
// that can receive Opus and leaves packet duration up to our local sender.
internal fun SessionDescription.forChirpAudio(): SessionDescription {
    val lines = description.lineSequence().filter { line ->
        !line.trimStart().startsWith("a=candidate:", ignoreCase = true) || isUdpCandidate(line)
    }.toList().dropLastWhile { it.isEmpty() }
    val result = mutableListOf<String>()
    val start = lines.indices.filter { lines[it].startsWith("m=") } + lines.size
    val session = lines.subList(0, start.first())
    result.addAll(session)
    val direction = session.firstOrNull { it in directions }
    val allowShortPackets = type == SessionDescription.Type.ANSWER && allowsTenMillis(session)
    for (i in 0 until start.lastIndex) {
        val section = lines.subList(start[i], start[i + 1])
        result.addAll(section)
        if (allowShortPackets && acceptsShortOpus(direction, section)) {
            result.add("a=ptime:10")
        }
    }
    return SessionDescription(type, result.joinToString("\r\n", postfix = if (description.endsWith('\n')) "\r\n" else ""))
}

private fun allowsTenMillis(scope: List<String>) = scope.none {
    it.startsWith("a=ptime:", true) ||
        it.startsWith("a=maxptime:", true) && (it.substringAfter(':').trim().toIntOrNull() ?: 0) < 10
}

private fun acceptsShortOpus(sessionDirection: String?, section: List<String>): Boolean {
    val media = section.first().split(whiteSpace)
    if (media.size < 4 || media[0] != "m=audio" || media[1].substringBefore('/').toIntOrNull() !in 1..65535 ||
        "RTP" !in media[2].split('/')) return false
    val direction = section.firstOrNull { it in directions } ?: sessionDirection
    if (direction == "a=sendonly" || direction == "a=inactive" || !allowsTenMillis(section)) return false
    val payloads = media.drop(3).toSet()
    val opus = section.firstNotNullOfOrNull { line ->
        if (!line.startsWith("a=rtpmap:")) return@firstNotNullOfOrNull null
        val map = line.substringAfter(':').split(whiteSpace, limit = 2)
        map.firstOrNull()?.takeIf { it in payloads && map.size == 2 && map[1].substringBefore('/').equals("opus", true) }
    } ?: return false
    for (line in section) {
        if (!line.startsWith("a=fmtp:")) continue
        val pair = line.substringAfter(':').split(whiteSpace, limit = 2)
        if (pair.first() != opus) continue
        if (pair.size != 2) return false
        for (parameter in pair[1].split(';')) {
            if (!parameter.substringBefore('=').trim().equals("minptime", true)) continue
            if (parameter.substringAfter('=', "").trim().toIntOrNull() !in 1..10) return false
        }
    }
    return true
}
