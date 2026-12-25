package app.phrasematch.knowledge

/**
 * #151's ranking rule for the approved candidates of one sense's outgoing
 * assertions — the only thing that decides the order of a projection's
 * counterpart array, because array position is rank.
 *
 * The owner's "all defaults" answer approves the simplest rule the stored
 * data supports, and it is pinned here so the integration fixture's pinned
 * order has one source:
 *
 * 1. **Ranking weight:** the reviewer-assigned stored rank of the accepted
 *    edge, ascending — rank 1 is best, exactly what V7's `rank` column and
 *    [KnowledgeSeed]'s rank documentation say it means. A candidate whose
 *    edge carries no reviewer rank yet sorts after every ranked candidate,
 *    at the end, rather than being dropped: an unranked approved claim is
 *    still an approved claim.
 * 2. **Deterministic tie-break:** candidates with equal (or equally absent)
 *    stored rank are ordered by their target sense id, the UUID's canonical
 *    string form ascending. The tie-break is data, not arrival order: it is
 *    the same on every run and every database, because the sense ids are
 *    the name-derived ids #150's import files.
 * 3. **Maximum variants:** [MAX_VARIANTS] — a projection never carries more
 *    than this many counterparts; the ranked list is truncated after the
 *    ordering above, so what is cut is always the weakest tail.
 *
 * The rule is pure and total: the same candidate list always ranks to the
 * same output, which is what makes the fixture's pinned ranked ids
 * checkable.
 */
object CounterpartRanker {

    /** The default ceiling on the counterparts one projection carries. */
    const val MAX_VARIANTS: Int = 5

    /**
     * Ranks [candidates] into the served order and maps them to their
     * projected form. Callers filter by the requested target language
     * before calling — every candidate handed in here is already approved
     * and already in the target language.
     */
    fun rank(candidates: List<CounterpartCandidate>): List<RankedCounterpart> =
        candidates
            .sortedWith(ORDER)
            .take(MAX_VARIANTS)
            .map { candidate ->
                RankedCounterpart(
                    assertionId = candidate.assertionId,
                    targetSenseId = candidate.targetSenseId,
                    language = candidate.language,
                    displayText = candidate.displayText,
                    gloss = candidate.gloss,
                )
            }

    /**
     * The approved ordering: stored rank ascending with unranked candidates
     * last, then the deterministic tie-break on the target sense id.
     */
    private val ORDER: Comparator<CounterpartCandidate> =
        compareBy<CounterpartCandidate>(
            { it.storedRank == null },
            { it.storedRank ?: Int.MAX_VALUE },
        ).thenBy { it.targetSenseId.toString() }
}
