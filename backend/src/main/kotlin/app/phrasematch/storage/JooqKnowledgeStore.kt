package app.phrasematch.storage

import app.phrasematch.knowledge.CounterpartCandidate
import app.phrasematch.knowledge.CounterpartProjection
import app.phrasematch.knowledge.CounterpartRanker
import app.phrasematch.knowledge.KnowledgeSeed
import app.phrasematch.knowledge.StoredLookupPort
import app.phrasematch.knowledge.StoredLookupRequest
import app.phrasematch.knowledge.StoredLookupResult
import app.phrasematch.knowledge.seedAssertionId
import app.phrasematch.knowledge.seedEvidenceId
import app.phrasematch.knowledge.seedExpressionId
import app.phrasematch.knowledge.seedMeaningKnotId
import app.phrasematch.knowledge.seedSenseId
import app.phrasematch.storage.jooq.tables.AssertionEvidence
import app.phrasematch.storage.jooq.tables.DirectedAssertions
import app.phrasematch.storage.jooq.tables.Evidence
import app.phrasematch.storage.jooq.tables.Expressions
import app.phrasematch.storage.jooq.tables.MeaningKnots
import app.phrasematch.storage.jooq.tables.Senses
import java.sql.SQLException
import javax.sql.DataSource
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.exception.DataAccessException as JooqDataAccessException
import org.springframework.jdbc.UncategorizedSQLException
import org.springframework.stereotype.Repository

/**
 * #150: the directed knowledge tables on jOOQ against PostgreSQL, using the
 * same generated models (#147) and the same `DSL.using(dataSource)` pattern as
 * [JooqSessionStore]. This is the first store of the sense-level knowledge
 * graph (#108's reviewed ontology); the V1 card catalog in `card_documents`
 * is a separate catalog that coexists with it — nothing here reads or writes
 * the V1 tables.
 *
 * [importSeed] is the whole import in one jOOQ-managed transaction: every
 * insert is `ON CONFLICT DO NOTHING` against a name-based uuid derived from
 * the record's own key ([KnowledgeSeed]'s id functions), so importing the
 * same seed twice re-derives the same rows and skips them — repeatability is
 * the conflict skip, not a delete-then-reload — and a failure partway through
 * rolls the entire seed back rather than leaving a partial graph. Validation
 * runs before the transaction opens, so a seed naming an undeclared sense
 * never reaches an insert.
 *
 * Direction is stored, never inferred: one seed assertion produces exactly
 * one `directed_assertions` row from source to target. The reverse direction
 * exists only if a seed says so, which is the modeling invariant the UNIQUE
 * pair constraint on `(source_sense_id, target_sense_id)` makes structural.
 */
@Repository
class JooqKnowledgeStore(dataSource: DataSource) : StoredLookupPort {

    private val dsl = DSL.using(dataSource, SQLDialect.POSTGRES)

    private val expressions = Expressions.EXPRESSIONS

    private val meaningKnots = MeaningKnots.MEANING_KNOTS

    private val senses = Senses.SENSES

    private val evidence = Evidence.EVIDENCE

    private val assertions = DirectedAssertions.DIRECTED_ASSERTIONS

    private val assertionEvidence = AssertionEvidence.ASSERTION_EVIDENCE

    /**
     * Imports one approved seed in a single transaction: meaning knots,
     * expressions, senses, evidence, the directed assertions between senses,
     * and the assertion-evidence links, each insert skipping the rows a
     * previous import already filed under the same name-derived ids.
     *
     * @throws IllegalStateException when [KnowledgeSeed.problems] is not
     * empty; nothing is written in that case.
     */
    internal fun importSeed(seed: KnowledgeSeed) {
        val problems = seed.problems()
        check(problems.isEmpty()) {
            "the knowledge seed failed validation, importing nothing: ${problems.joinToString("; ")}"
        }

        val knotLabels = seed.meaningKnots.associate { it.key to it.label }
        val expressionByKey = seed.expressions.associateBy { it.key }

        dsl.transactionResult { configuration ->
            val tx = DSL.using(configuration)

            for (knot in seed.meaningKnots) {
                tx.insertInto(meaningKnots)
                    .set(meaningKnots.ID, seedMeaningKnotId(knot.label))
                    .set(meaningKnots.LABEL, knot.label)
                    .onConflictDoNothing()
                    .execute()
            }

            for (expression in seed.expressions) {
                tx.insertInto(this.expressions)
                    .set(this.expressions.ID, seedExpressionId(expression.language, expression.normalizedText))
                    .set(this.expressions.LANGUAGE, expression.language)
                    .set(this.expressions.DISPLAY_TEXT, expression.displayText)
                    .set(this.expressions.NORMALIZED_TEXT, expression.normalizedText)
                    .onConflictDoNothing()
                    .execute()
            }

            for (expression in seed.expressions) {
                for (sense in expression.senses) {
                    tx.insertInto(senses)
                        .set(senses.ID, seedSenseId(expression.language, expression.normalizedText, sense.key))
                        .set(senses.EXPRESSION_ID, seedExpressionId(expression.language, expression.normalizedText))
                        .set(senses.SENSE_KEY, sense.key)
                        .set(senses.GLOSS, sense.gloss)
                        .set(senses.MEANING_KNOT_ID, seedMeaningKnotId(knotLabels.getValue(sense.meaningKnot)))
                        .onConflictDoNothing()
                        .execute()
                }
            }

            for (assertion in seed.directedAssertions) {
                val sourceExpression = expressionByKey.getValue(assertion.source.expression)
                val targetExpression = expressionByKey.getValue(assertion.target.expression)
                val sourceSenseId = seedSenseId(sourceExpression.language, sourceExpression.normalizedText, assertion.source.sense)
                val targetSenseId = seedSenseId(targetExpression.language, targetExpression.normalizedText, assertion.target.sense)
                val assertionId = seedAssertionId(sourceSenseId, targetSenseId)

                tx.insertInto(assertions)
                    .set(assertions.ID, assertionId)
                    .set(assertions.SOURCE_SENSE_ID, sourceSenseId)
                    .set(assertions.TARGET_SENSE_ID, targetSenseId)
                    .set(assertions.KIND, assertion.kind)
                    .set(assertions.REVIEW_STATUS, assertion.reviewStatus)
                    .set(assertions.RANK, assertion.rank)
                    .onConflictDoNothing()
                    .execute()

                for (reference in assertion.evidence) {
                    val evidenceId = seedEvidenceId(reference.source, reference.locator)
                    tx.insertInto(evidence)
                        .set(this.evidence.ID, evidenceId)
                        .set(this.evidence.SOURCE, reference.source)
                        .set(this.evidence.LOCATOR, reference.locator)
                        .onConflictDoNothing()
                        .execute()
                    tx.insertInto(assertionEvidence)
                        .set(assertionEvidence.ASSERTION_ID, assertionId)
                        .set(assertionEvidence.EVIDENCE_ID, evidenceId)
                        .onConflictDoNothing()
                        .execute()
                }
            }
        }
    }

    /**
     * #151's stored lookup port: the exact-sense read behind
     * `GET /api/v2/senses/{senseId}`.
     *
     * The query is the ticket's filter-before-projection rule made literal:
     * one statement walks the source sense's *outgoing* assertions
     * (`source_sense_id = the requested sense`), keeps only the approved
     * ones (#108's vocabularies: `kind = 'variant'`,
     * `review_status = 'accepted'` — unreviewed and rejected claims stay
     * invisible), and joins to the target sense's expression to keep only
     * the rows whose language is the requested target. A candidate in
     * another language never reaches the ranking, so an exact usable hit
     * is one read plus [CounterpartRanker]'s pure ordering — no provider,
     * no embedding, no generation.
     *
     * A sense that exists answers [StoredLookupResult.Found] with its
     * projection even when the filter leaves no counterpart (the walk
     * simply found nothing approved in that language); a sense id no row
     * carries answers [StoredLookupResult.NotFound].
     */
    override fun find(request: StoredLookupRequest): StoredLookupResult =
        translatingFailures("stored sense lookup") {
            val senseStored = dsl.fetchCount(senses.where(senses.ID.eq(request.senseId))) > 0
            if (!senseStored) {
                return@translatingFailures StoredLookupResult.NotFound
            }

            val candidates = dsl
                .select(
                    assertions.ID,
                    assertions.TARGET_SENSE_ID,
                    assertions.RANK,
                    senses.GLOSS,
                    expressions.LANGUAGE,
                    expressions.DISPLAY_TEXT,
                )
                .from(assertions)
                .join(senses).on(assertions.TARGET_SENSE_ID.eq(senses.ID))
                .join(expressions).on(senses.EXPRESSION_ID.eq(expressions.ID))
                .where(assertions.SOURCE_SENSE_ID.eq(request.senseId))
                .and(assertions.KIND.eq("variant"))
                .and(assertions.REVIEW_STATUS.eq("accepted"))
                .and(expressions.LANGUAGE.eq(request.targetLanguage))
                .fetch { record ->
                    CounterpartCandidate(
                        assertionId = record.get(assertions.ID),
                        targetSenseId = record.get(assertions.TARGET_SENSE_ID),
                        language = record.get(expressions.LANGUAGE),
                        displayText = record.get(expressions.DISPLAY_TEXT),
                        gloss = record.get(senses.GLOSS),
                        storedRank = record.get(assertions.RANK),
                    )
                }

            StoredLookupResult.Found(
                CounterpartProjection(
                    schemaVersion = CounterpartProjection.SCHEMA_VERSION,
                    senseId = request.senseId,
                    targetLanguage = request.targetLanguage,
                    counterparts = CounterpartRanker.rank(candidates),
                ),
            )
        }

    /**
     * jOOQ reports a failed statement as its own `DataAccessException`,
     * outside Spring's DAO hierarchy, so the route's storage verdict —
     * 503 `storage_failure`, decided on Spring's hierarchy by the shared
     * error handler — would never see it. The failure is translated at this
     * boundary, the same translation [JooqSessionStore] makes, rather than
     * leaking a jOOQ type into the HTTP layer.
     */
    private fun <T> translatingFailures(task: String, statements: () -> T): T =
        try {
            statements()
        } catch (failure: JooqDataAccessException) {
            val sql = failure.getCause(SQLException::class.java)
                ?: SQLException(failure.message, failure.sqlState(), failure)
            throw UncategorizedSQLException(task, "", sql)
        }
}
