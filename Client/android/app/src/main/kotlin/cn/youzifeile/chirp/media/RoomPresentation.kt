package cn.youzifeile.chirp.media

/** Ordering only. An invitation and an existing exchange may precede the first pair report. */
internal enum class CheckAction { Accept, Resume, Start, Repeat }

internal data class VerificationRow(
    val author: RoomAuthor, val status: PairStatus?, val choice: VerificationChoice?, val action: CheckAction,
) {
    val folded get() = status == PairStatus.Complete && action == CheckAction.Repeat
}

internal fun RoomSecurity.verificationRows(
    members: List<RoomAuthor>, choices: List<VerificationChoice>, resuming: VerificationChoice?,
): List<VerificationRow> {
    if (level == SecurityLevel.Unsafe) return emptyList()
    return members.filter { it.remote }.mapNotNull { author ->
        val status = mine.singleOrNull { it.second == author.entry }?.status
        val choice = choices.singleOrNull { it.author.sameDevice(author) }
        val resume = resuming != null && resuming.target == choice?.target
        val action = when {
            resume -> CheckAction.Resume
            choice?.invitation != null -> CheckAction.Accept
            status == PairStatus.CheckDevice -> CheckAction.Start
            status != null || author.identity == RoomIdentity.Verified -> CheckAction.Repeat
            else -> CheckAction.Start
        }
        VerificationRow(author, status, choice, action)
    }.sortedBy { it.action }
}

/** A previous round may explain a cutover, but never runs another countdown. */
internal fun KeySchedule.ringFraction(now: Long, members: Int): Float? {
    if (previous || sample.interval <= 0 || sample.number < 1 ||
        sample.remainingSeconds(now, members) == null || sample.target <= now) return null
    return ((sample.target - now).toFloat() / sample.interval).coerceAtMost(1f)
}
